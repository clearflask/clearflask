// SPDX-FileCopyrightText: 2019-2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.core.image;

import com.google.common.primitives.Bytes;
import com.google.inject.Inject;
import com.smotana.clearflask.testutil.AbstractTest;
import com.smotana.clearflask.web.ApiException;
import org.junit.Test;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageOutputStream;
import javax.ws.rs.core.Response;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.zip.CRC32;
import java.util.zip.DeflaterOutputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

public class ImageNormalizationLimitsTest extends AbstractTest {

    @Inject
    private ImageNormalization normalization;

    @Override
    protected void configure() {
        super.configure();

        install(ImageNormalizationImpl.module());
    }

    @Test(timeout = 10_000L)
    public void rejectsSvg() throws Exception {
        assertUnsupported(resource("smotana-logo-master.svg"));
        assertUnsupported(("<svg xmlns=\"http://www.w3.org/2000/svg\" xmlns:xlink=\"http://www.w3.org/1999/xlink\" width=\"20\" height=\"20\">"
                + "<g id=\"a\"><rect width=\"1\" height=\"1\"/></g>"
                + "<g id=\"b\"><use xlink:href=\"#a\"/><use xlink:href=\"#a\"/></g>"
                + "<use xlink:href=\"#b\"/></svg>").getBytes(StandardCharsets.UTF_8));
    }

    @Test(timeout = 10_000L)
    public void rejectsIcoWithMismatchedEmbeddedPng() throws Exception {
        assertUnsupported(resource("favicon.ico"));
        byte[] png = png(100, 100);
        assertUnsupported(ByteBuffer.allocate(22 + png.length).order(ByteOrder.LITTLE_ENDIAN)
                .putShort((short) 0).putShort((short) 1).putShort((short) 1)
                .put((byte) 16).put((byte) 16).put((byte) 0).put((byte) 0)
                .putShort((short) 1).putShort((short) 32).putInt(png.length).putInt(22)
                .put(png).array());
    }

    @Test(timeout = 10_000L)
    public void rejectsBmpWithMismatchedEmbeddedPng() throws Exception {
        byte[] png = png(100, 100);
        assertUnsupported(ByteBuffer.allocate(54 + png.length).order(ByteOrder.LITTLE_ENDIAN)
                .put((byte) 'B').put((byte) 'M').putInt(54 + png.length).putInt(0).putInt(54)
                .putInt(40).putInt(16).putInt(16).putShort((short) 1).putShort((short) 0)
                .putInt(5).putInt(png.length).putInt(0).putInt(0).putInt(0).putInt(0)
                .put(png).array());
    }

    @Test(timeout = 10_000L)
    public void rejectsTiffAndGarbage() throws Exception {
        ByteArrayOutputStream tiff = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(20, 20, BufferedImage.TYPE_INT_RGB), "tiff", tiff);
        assertUnsupported(tiff.toByteArray());
        assertUnsupported("not an image".getBytes(StandardCharsets.UTF_8));
        assertUnsupported(new byte[0]);
    }

    @Test(timeout = 10_000L)
    public void rejectsJpegWithRepeatedScans() throws Exception {
        byte[] jpeg = progressiveJpeg(64, 64);
        assertEquals("image/jpeg", normalization.normalize(jpeg).getMediaType());

        int lastScan = Bytes.lastIndexOf(jpeg, (byte) 0xDA) - 1;
        byte[] scan = Arrays.copyOfRange(jpeg, lastScan, jpeg.length - 2);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(jpeg, 0, jpeg.length - 2);
        for (int i = 0; i < 200; i++) {
            out.write(scan);
        }
        out.write(jpeg, jpeg.length - 2, 2);
        assertUnsupported(out.toByteArray());
    }

    @Test(timeout = 10_000L)
    public void countsBytesPerPixel() throws Exception {
        // The test JVM heap may be large, so rely on the configured limit
        configSet(ImageNormalizationImpl.Config.class, "maxPixels", "10000");
        assertEquals("image/jpeg", normalization.normalize(png(100, 100)).getMediaType());
        assertUnsupported(png(101, 100));
        assertUnsupported(pngHeader(100, 100, 16, 6));
    }

    private void assertUnsupported(byte[] imgBytes) {
        try {
            normalization.normalize(imgBytes);
        } catch (ApiException ex) {
            assertEquals(Response.Status.UNSUPPORTED_MEDIA_TYPE, ex.getStatus());
            return;
        }
        fail("Expected image to be rejected");
    }

    private static byte[] resource(String name) throws Exception {
        return Thread.currentThread().getContextClassLoader().getResourceAsStream(name).readAllBytes();
    }

    private static byte[] png(int width, int height) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), "png", out);
        return out.toByteArray();
    }

    private static byte[] pngHeader(int width, int height, int bitDepth, int colorType) throws Exception {
        byte[] ihdr = ByteBuffer.allocate(13).putInt(width).putInt(height)
                .put((byte) bitDepth).put((byte) colorType).put((byte) 0).put((byte) 0).put((byte) 0).array();
        ByteArrayOutputStream idat = new ByteArrayOutputStream();
        try (DeflaterOutputStream deflater = new DeflaterOutputStream(idat)) {
            deflater.write(new byte[height * (1 + width * 8)]);
        }
        return Bytes.concat(
                new byte[]{(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'},
                chunk("IHDR", ihdr), chunk("IDAT", idat.toByteArray()), chunk("IEND", new byte[0]));
    }

    private static byte[] chunk(String type, byte[] data) {
        byte[] typeAndData = Bytes.concat(type.getBytes(StandardCharsets.US_ASCII), data);
        CRC32 crc = new CRC32();
        crc.update(typeAndData);
        return ByteBuffer.allocate(12 + data.length).putInt(data.length).put(typeAndData).putInt((int) crc.getValue()).array();
    }

    private static byte[] progressiveJpeg(int width, int height) throws Exception {
        ImageWriter writer = ImageIO.getImageWritersByFormatName("jpg").next();
        ImageWriteParam param = writer.getDefaultWriteParam();
        param.setProgressiveMode(ImageWriteParam.MODE_DEFAULT);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ImageOutputStream ios = ImageIO.createImageOutputStream(out)) {
            writer.setOutput(ios);
            writer.write(null, new IIOImage(new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), null, null), param);
        }
        return out.toByteArray();
    }
}
