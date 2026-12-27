// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.core.image;

import com.google.common.collect.HashMultiset;
import com.google.common.collect.Multiset;
import com.google.common.collect.Sets;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.Module;
import com.kik.config.ice.ConfigSystem;
import com.kik.config.ice.annotations.DefaultValue;
import com.smotana.clearflask.store.ContentStore.ContentType;
import com.smotana.clearflask.util.KeyedConcurrencyLimiter;
import com.smotana.clearflask.web.ApiException;
import lombok.extern.slf4j.Slf4j;

import javax.imageio.*;
import javax.imageio.plugins.jpeg.JPEGImageWriteParam;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.ImageOutputStream;
import javax.ws.rs.core.Response;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Duration;
import java.util.Iterator;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

@Slf4j
public class ImageNormalizationImpl implements ImageNormalization {

    public interface Config {
        @DefaultValue("0.8")
        float compressionQuality();

        @DefaultValue("1024")
        double maxWidth();

        @DefaultValue("2048")
        double maxHeight();

        @DefaultValue("true")
        boolean keepGifsAsIs();

        /** Animated GIFs are stored and served without being compressed. Matches the largest image of the editor. */
        @DefaultValue("10485760")
        long maxAnimatedGifBytes();

        /**
         * Decoding allocates width x height x 4 bytes regardless of the compressed size; a tiny PNG declaring
         * 30k x 30k pixels would need 3.6GB. Checked against the header before decoding. 25M pixels (5000 x 5000,
         * ~100MB decoded) comfortably covers 4K and 8K screenshots while keeping a few concurrent uploads within
         * the server heap; images are resized to a fraction of that anyway.
         */
        @DefaultValue("25000000")
        long maxPixels();

        /**
         * The JPEG decoder walks the whole image once per scan, so decoding time grows with this number. Progressive
         * files have about 10 scans.
         */
        @DefaultValue("50")
        int maxJpegScans();

        /**
         * Limits the decoding time, which grows with pixels times scans. Allows for a 15 megapixel photo with 10 scans;
         * photos straight from a camera have a single one.
         */
        @DefaultValue("150000000")
        long maxJpegScannedPixels();

        /**
         * JPEGs with several scans and more pixels times scans than this take longer to decode than any image with a
         * single scan. Only one of them is decoded at a time, so that others always have a free place.
         */
        @DefaultValue("40000000")
        long slowJpegScannedPixels();

        /** Such JPEGs being decoded or waiting for it, each from a different project. Further ones are refused. */
        @DefaultValue("3")
        int maxPendingSlowJpegs();

        /** Bounds the memory and CPU taken by decoding, across all uploads. */
        @DefaultValue("2")
        int maxConcurrentDecodes();

        /** Uploads being decoded or waiting for it, further ones are refused. Each one occupies a request thread. */
        @DefaultValue("10")
        int maxPendingDecodes();

        /**
         * Same for each project, which also only gets to decode one image at a time. Once half of all places are taken,
         * the rest is kept for projects that have none.
         */
        @DefaultValue("4")
        int maxPendingDecodesPerProject();

        /** How long an upload waits for its turn to be decoded before it is refused. */
        @DefaultValue("PT10S")
        Duration decodeWaitTimeout();
    }

    private static final String COMMENT_INDEX = "comment";
    private static final int BITS_PER_PIXEL_BASELINE = 32;

    @Inject
    private Config config;

    private Semaphore decodeSemaphore;
    private Semaphore slowDecodeSemaphore;
    private KeyedConcurrencyLimiter projectDecodeLimiter;
    /** Projects of uploads being decoded or waiting for it. Also guards {@link #pendingSlowProjects} */
    private final Multiset<String> pendingProjects = HashMultiset.create();
    private final Set<String> pendingSlowProjects = Sets.newHashSet();

    @Inject
    private void setup() {
        decodeSemaphore = new Semaphore(config.maxConcurrentDecodes(), true);
        slowDecodeSemaphore = new Semaphore(1, true);
        projectDecodeLimiter = new KeyedConcurrencyLimiter(1, config.decodeWaitTimeout());
    }

    @Override
    public Image normalize(String projectId, byte[] imgBytes) throws ApiException {
        return normalize(projectId, imgBytes, config.maxWidth(), config.maxHeight(), false);
    }

    @Override
    public Image normalize(String projectId, byte[] imgBytes, double maxWidth, double maxHeight) throws ApiException {
        return normalize(projectId, imgBytes, maxWidth, maxHeight, true);
    }

    private Image normalize(String projectId, byte[] imgBytes, double maxWidth, double maxHeight, boolean gifMustFit) throws ApiException {
        String format = detectFormat(imgBytes)
                .orElseThrow(() -> new ApiException(Response.Status.UNSUPPORTED_MEDIA_TYPE, "Unsupported format, must be PNG, JPEG or GIF"));
        int scans = "jpeg".equals(format) ? countJpegScans(imgBytes) : 1;
        if (scans > config.maxJpegScans()) {
            throw new ApiException(Response.Status.UNSUPPORTED_MEDIA_TYPE, "Image is too complex");
        }

        // Only reads headers until it is known how expensive decoding is
        ImageReader imageReader = ImageIO.getImageReadersByFormatName(format).next();
        try (ImageInputStream iis = new ByteArrayImageInputStream(imgBytes)) {
            // Metadata is not used, and PNG text chunks are compressed without a bound on their inflated size
            imageReader.setInput(iis, false, true);
            // Others are never animated, and counting walks the whole file
            int numImages = "gif".equals(format) ? imageReader.getNumImages(true) : 1;

            if (numImages < 1) {
                throw new ApiException(Response.Status.UNSUPPORTED_MEDIA_TYPE, "Empty image");
            }
            long pixels = (long) imageReader.getWidth(0) * (long) imageReader.getHeight(0);
            // The pixel limit assumes 4 bytes per pixel, a 16-bit PNG takes twice that
            Iterator<ImageTypeSpecifier> imageTypes = imageReader.getImageTypes(0);
            int bitsPerPixel = imageTypes.hasNext()
                    ? Math.max(BITS_PER_PIXEL_BASELINE, imageTypes.next().getColorModel().getPixelSize())
                    : BITS_PER_PIXEL_BASELINE;
            // One image may take at most a quarter of the heap, which is as little as 256MB on small installs
            long maxPixels = Math.min(config.maxPixels(), Runtime.getRuntime().maxMemory() / 4 / (BITS_PER_PIXEL_BASELINE / 8));
            if (pixels > maxPixels * BITS_PER_PIXEL_BASELINE / bitsPerPixel) {
                throw new ApiException(Response.Status.UNSUPPORTED_MEDIA_TYPE, "Image dimensions are too large");
            }
            if (scans > 1 && pixels * scans > config.maxJpegScannedPixels()) {
                throw new ApiException(Response.Status.UNSUPPORTED_MEDIA_TYPE, "Image is too complex, please reduce its size or save it as non-progressive");
            }
            if (numImages > 1 && config.keepGifsAsIs()) {
                boolean isTooLarge = imgBytes.length > config.maxAnimatedGifBytes();
                if (!isTooLarge && (!gifMustFit || gifFits(imgBytes, maxWidth, maxHeight))) {
                    return new Image(ContentType.GIF.getMediaType(), imgBytes);
                } else if (!gifMustFit) {
                    throw new ApiException(Response.Status.REQUEST_ENTITY_TOO_LARGE, "Animated image is too large, must be at most "
                            + (config.maxAnimatedGifBytes() / 1024 / 1024) + "MB");
                }
            }
            return decodeInTurn(projectId, imageReader, scans > 1 && pixels * scans > config.slowJpegScannedPixels(), maxWidth, maxHeight);
        } catch (IOException ex) {
            throw new ApiException(Response.Status.UNSUPPORTED_MEDIA_TYPE, "Corrupted image", ex);
        } finally {
            imageReader.dispose();
        }
    }

    private Image decodeInTurn(String projectId, ImageReader imageReader, boolean isSlow, double maxWidth, double maxHeight) throws IOException {
        if (!addPending(projectId, isSlow)) {
            throw tooManyImages();
        }
        try (KeyedConcurrencyLimiter.Permit projectDecodePermit = projectDecodeLimiter.acquire(projectId)
                .orElseThrow(ImageNormalizationImpl::tooManyImages);
             KeyedConcurrencyLimiter.Permit slowDecodePermit = isSlow ? acquire(slowDecodeSemaphore) : () -> {
             };
             KeyedConcurrencyLimiter.Permit decodePermit = acquire(decodeSemaphore)) {
            return writeJpeg(imageReader.read(0), maxWidth, maxHeight);
        } finally {
            removePending(projectId, isSlow);
        }
    }

    private boolean addPending(String projectId, boolean isSlow) {
        synchronized (pendingProjects) {
            int projectCount = pendingProjects.count(projectId);
            if (pendingProjects.size() >= config.maxPendingDecodes()
                    || projectCount >= config.maxPendingDecodesPerProject()
                    || (projectCount > 0 && pendingProjects.size() >= config.maxPendingDecodes() / 2)) {
                return false;
            }
            if (isSlow && (pendingSlowProjects.size() >= config.maxPendingSlowJpegs()
                    || !pendingSlowProjects.add(projectId))) {
                return false;
            }
            pendingProjects.add(projectId);
            return true;
        }
    }

    private void removePending(String projectId, boolean isSlow) {
        synchronized (pendingProjects) {
            pendingProjects.remove(projectId);
            if (isSlow) {
                pendingSlowProjects.remove(projectId);
            }
        }
    }

    private KeyedConcurrencyLimiter.Permit acquire(Semaphore semaphore) {
        try {
            if (!semaphore.tryAcquire(config.decodeWaitTimeout().toMillis(), TimeUnit.MILLISECONDS)) {
                throw tooManyImages();
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new ApiException(Response.Status.SERVICE_UNAVAILABLE, "Interrupted while processing image", ex);
        }
        return semaphore::release;
    }

    private static ApiException tooManyImages() {
        return new ApiException(Response.Status.SERVICE_UNAVAILABLE, "Too many images are being processed, please try again");
    }

    /** Checks the size of the canvas from the header, individual frames may be smaller. */
    private static boolean gifFits(byte[] imgBytes, double maxWidth, double maxHeight) {
        int width = (imgBytes[6] & 0xFF) | (imgBytes[7] & 0xFF) << 8;
        int height = (imgBytes[8] & 0xFF) | (imgBytes[9] & 0xFF) << 8;
        return width <= maxWidth && height <= maxHeight;
    }

    /**
     * Only formats whose decoded size is known from the header are accepted. Others on the classpath are not: SVG
     * expands references without a limit, ICO and BMP can embed a PNG of any size, TIFF allocates by tile size. Matched
     * by magic bytes so that no other registered reader ever sees the data.
     */
    private static Optional<String> detectFormat(byte[] imgBytes) {
        if (startsWith(imgBytes, 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n')) {
            return Optional.of("png");
        } else if (startsWith(imgBytes, 0xFF, 0xD8, 0xFF)) {
            return Optional.of("jpeg");
        } else if (startsWith(imgBytes, 'G', 'I', 'F', '8')) {
            return Optional.of("gif");
        } else {
            return Optional.empty();
        }
    }

    private static boolean startsWith(byte[] bytes, int... prefix) {
        if (bytes.length < prefix.length) {
            return false;
        }
        for (int i = 0; i < prefix.length; i++) {
            if ((bytes[i] & 0xFF) != prefix[i]) {
                return false;
            }
        }
        return true;
    }

    /**
     * Counts the scans of the first image only, as whatever follows it may contain the marker by chance, such as the
     * video appended to a motion photo. Moves between markers the same way as the decoder, and where the decoder would
     * fail it carries on, so that it never counts fewer scans than are decoded.
     */
    private static int countJpegScans(byte[] imgBytes) {
        int scans = 0;
        int i = 0;
        while (i < imgBytes.length - 1) {
            int marker = imgBytes[i + 1] & 0xFF;
            // Anything between segments is skipped, including compressed data where 0xFF is followed by zero
            if (imgBytes[i] != (byte) 0xFF || marker == 0xFF) {
                i++;
                continue;
            }
            i += 2;
            if (marker == 0xD9) {
                if (scans > 0) {
                    break;
                }
                // Only had tables, the image follows
                while (i < imgBytes.length - 1 && (imgBytes[i] != (byte) 0xFF || imgBytes[i + 1] != (byte) 0xD8)) {
                    i++;
                }
            } else if (marker >= 0xC0 && (marker < 0xD0 || marker > 0xD8)) {
                if (marker == 0xDA) {
                    scans++;
                }
                if (i < imgBytes.length - 1) {
                    i += Math.max(2, (imgBytes[i] & 0xFF) << 8 | (imgBytes[i + 1] & 0xFF));
                }
            }
        }
        return scans;
    }

    /**
     * Write animated GIF with resized frames.
     * Note: This method preserves animation but may lose some metadata like frame delays.
     * For best quality, keep animated GIFs as-is using keepGifsAsIs=true (default).
     */
    private Image writeGif(ImageReader imageReader) {
        byte[] data;
        try (ByteArrayOutputStream out = new ByteArrayOutputStream();
             ImageOutputStream ios = ImageIO.createImageOutputStream(out)) {
            final ImageWriter writer = ImageIO.getImageWritersByFormatName("gif").next();
            writer.setOutput(ios);
            writer.prepareWriteSequence(imageReader.getStreamMetadata());
            int numImages = imageReader.getNumImages(true);
            for (int i = 0; i < numImages; i++) {
                BufferedImage frame = imageReader.read(i);
                BufferedImage resizedFrame = resizeImg(frame);
                // Preserve frame metadata (timing, disposal) if available
                IIOImage iioImage = new IIOImage(resizedFrame, null, imageReader.getImageMetadata(i));
                writer.writeToSequence(iioImage, writer.getDefaultWriteParam());
            }
            writer.endWriteSequence();
            ios.flush();
            data = out.toByteArray();
        } catch (IOException ex) {
            throw new ApiException(Response.Status.UNSUPPORTED_MEDIA_TYPE, "Corrupted image", ex);
        }
        return new Image(ContentType.GIF.getMediaType(), data);
    }

    private Image writeJpeg(BufferedImage image) {
        return writeJpeg(image, config.maxWidth(), config.maxHeight());
    }

    private Image writeJpeg(BufferedImage image, double maxWidth, double maxHeight) {
        if (image == null) {
            throw new ApiException(Response.Status.UNSUPPORTED_MEDIA_TYPE, "No image");
        }

        BufferedImage convertedImage = resizeImg(image, maxWidth, maxHeight);

        JPEGImageWriteParam jpegParams = new JPEGImageWriteParam(null);
        jpegParams.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
        jpegParams.setCompressionQuality(0.8f);

        byte[] data;
        try (ByteArrayOutputStream out = new ByteArrayOutputStream();
             ImageOutputStream ios = ImageIO.createImageOutputStream(out)) {
            final ImageWriter writer = ImageIO.getImageWritersByFormatName("jpg").next();
            writer.setOutput(ios);
            writer.write(null, new IIOImage(convertedImage, null, null), jpegParams);
            data = out.toByteArray();
        } catch (IOException ex) {
            throw new ApiException(Response.Status.UNSUPPORTED_MEDIA_TYPE, "Corrupted image", ex);
        }
        return new Image(ContentType.JPEG.getMediaType(), data);
    }

    private BufferedImage resizeImg(BufferedImage image) {
        return resizeImg(image, config.maxWidth(), config.maxHeight());
    }

    private BufferedImage resizeImg(BufferedImage image, double maxWidth, double maxHeight) {
        Dimension scaledDimension = getScaledDimension(image.getWidth(), image.getHeight(), maxWidth, maxHeight);
        final BufferedImage convertedImage = new BufferedImage(
                (int) scaledDimension.getWidth(),
                (int) scaledDimension.getHeight(),
                BufferedImage.TYPE_INT_RGB);

        convertedImage.createGraphics().drawImage(
                image,
                0,
                0,
                convertedImage.getWidth(),
                convertedImage.getHeight(),
                Color.WHITE,
                null);

        return convertedImage;
    }

    Dimension getScaledDimension(double imageWidth, double imageHeight, double boundaryWidth, double boundaryHeight) {
        double ratio = Math.min(boundaryWidth / imageWidth, boundaryHeight / imageHeight);
        return ratio >= 1d
                ? new Dimension((int) imageWidth, (int) imageHeight)
                : new Dimension((int) (imageWidth * ratio), (int) (imageHeight * ratio));
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(ImageNormalization.class).to(ImageNormalizationImpl.class).asEagerSingleton();
                install(ConfigSystem.configModule(Config.class));
            }
        };
    }
}
