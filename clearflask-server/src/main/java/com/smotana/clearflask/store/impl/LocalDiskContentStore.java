// SPDX-FileCopyrightText: 2019-2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.impl;

import com.amazonaws.services.s3.Headers;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Strings;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.Module;
import com.google.inject.multibindings.Multibinder;
import com.kik.config.ice.ConfigSystem;
import com.kik.config.ice.annotations.DefaultValue;
import com.smotana.clearflask.core.ManagedService;
import com.smotana.clearflask.store.ContentStore;
import com.smotana.clearflask.util.IdUtil;
import com.smotana.clearflask.web.Application;
import com.smotana.clearflask.web.security.AuthCookieImpl;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;

import javax.ws.rs.WebApplicationException;
import javax.ws.rs.core.Response;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.Collection;
import java.util.Comparator;
import java.util.Optional;

/**
 * A {@link ContentStore} that keeps uploaded content on the local filesystem instead of S3.
 *
 * Intended for the lean self-host stack (no localstack). Local disk is not publicly reachable, so
 * content is always served back through the same {@code /api/.../content/proxy/...} endpoint the S3
 * store uses in proxy mode; {@link #signUrl(ContentUrl)} therefore always returns a proxy URL. Same as
 * S3 presigned URLs, it is signed and expires; the signature is carried in the same query parameters.
 *
 * Persisted content URLs use the same {@code scheme://hostname/img/ugc/...} shape and key layout as
 * {@link S3ContentStore} so URL parsing stays consistent across a switch between the two stores.
 */
@Slf4j
public class LocalDiskContentStore extends ManagedService implements ContentStore {

    /** Kept next to the content, outside of {@link ContentLinks#KEY_PREFIX}, so links survive a restart without configuration. */
    private static final String SIGNING_KEY_FILE_NAME = ".url-signing-key";


    public interface Config {
        @DefaultValue("/opt/clearflask/content")
        String baseDir();

        /** Only used to form the stored content URL; never resolved over the network. */
        @DefaultValue("content.clearflask.selfhost")
        String hostname();

        /** Scheme of links to content. If empty, follows whether the install uses HTTPS according to the cookie setting. */
        @DefaultValue("")
        String scheme();

        /** Links stay valid for up to one hour longer as their expiry is rounded up. */
        @DefaultValue("P1D")
        Duration signedUrlExpiry();
    }

    @Inject
    private Application.Config configApp;
    @Inject
    private Config config;
    @Inject(optional = true)
    private AuthCookieImpl.Config configAuthCookie;

    private byte[] signingKey;

    @Override
    protected void serviceStart() throws Exception {
        Files.createDirectories(baseDirPath());
    }

    /** Loaded on first use as Guice starts a different instance of this class than the one it injects. */
    private synchronized byte[] getSigningKey() {
        if (signingKey == null) {
            signingKey = loadOrCreateSigningKey();
        }
        return signingKey;
    }

    private byte[] loadOrCreateSigningKey() {
        byte[] key = ContentLinks.generateSigningKey();
        Path keyPath = baseDirPath().resolve(SIGNING_KEY_FILE_NAME);
        try {
            if (Files.exists(keyPath)) {
                byte[] existingKey = Files.readAllBytes(keyPath);
                if (existingKey.length == ContentLinks.SIGNING_KEY_BYTES) {
                    return existingKey;
                }
            }
            Files.createDirectories(keyPath.getParent());
            // Temporary files are only accessible by the owner
            Path tempPath = Files.createTempFile(baseDirPath(), SIGNING_KEY_FILE_NAME, null);
            Files.write(tempPath, key);
            Files.move(tempPath, keyPath, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException ex) {
            log.warn("Failed to persist content signing key, existing content links will stop working on restart", ex);
        }
        return key;
    }

    @Override
    public String getScheme() {
        if (!Strings.isNullOrEmpty(config.scheme())) {
            return config.scheme();
        }
        return configAuthCookie == null || configAuthCookie.authCookieSecure() ? "https" : "http";
    }

    @Override
    public ContentUrl upload(String projectId, String userId, ContentType contentType, InputStream inputStream, int length) {
        return upload(projectId, userId, contentType, inputStream, length,
                IdUtil.randomId() + "." + contentType.getExtension());
    }

    @Override
    @SneakyThrows
    public ContentUrl upload(String projectId, String userId, ContentType contentType, InputStream inputStream, int length, String fileName) {
        ContentUrl contentUrl = generateContentUrl(projectId, userId, contentType, fileName);
        Path filePath = resolveKeyToPath(contentUrl.getKey());
        Files.createDirectories(filePath.getParent());
        try (InputStream in = inputStream) {
            Files.copy(in, filePath, StandardCopyOption.REPLACE_EXISTING);
        }
        return contentUrl;
    }

    @Override
    public String uploadAndSign(String projectId, String userId, ContentType contentType, InputStream inputStream, int length) {
        return signUrl(upload(projectId, userId, contentType, inputStream, length));
    }

    @Override
    public String uploadAndSign(String projectId, String userId, ContentType contentType, InputStream inputStream, int length, String fileName) {
        return signUrl(upload(projectId, userId, contentType, inputStream, length, fileName));
    }

    @Override
    public void proxy(String projectId, String userId, String object, String xAmzSecurityToken, String xAmzAlgorithm, String xAmzDate, String xAmzSignedHeaders, String xAmzExpires, String xAmzCredential, String xAmzSignature) throws WebApplicationException {
        Path filePath = resolveKeyToPath(getContentKey(projectId, userId, object));
        if (!ContentLinks.isSignatureValid(getSigningKey(), projectId, userId, object, xAmzDate, xAmzExpires, xAmzSignature)) {
            throw new WebApplicationException(Response.Status.FORBIDDEN);
        }
        if (!Files.isRegularFile(filePath)) {
            throw new WebApplicationException(Response.Status.NOT_FOUND);
        }
        // Closed by whoever writes the response
        FileInputStream content;
        long length;
        try {
            content = new FileInputStream(filePath.toFile());
            length = content.getChannel().size();
        } catch (IOException ex) {
            log.info("Failed to read local content projectId {} userId {} object {}", projectId, userId, object, ex);
            throw new WebApplicationException(Response.Status.NOT_FOUND);
        }
        throw new WebApplicationException(Response
                .status(Response.Status.OK)
                .entity(content)
                .header(Headers.CONTENT_TYPE, contentTypeForFileName(object).getMediaType())
                .header(Headers.CONTENT_LENGTH, length)
                .build());
    }

    @Override
    @SneakyThrows
    public Optional<InputStream> read(ContentUrl contentUrl) {
        if (!contentUrl.isValidName()) {
            return Optional.empty();
        }
        try {
            return Optional.of(Files.newInputStream(resolveKeyToPath(contentUrl.getKey())));
        } catch (NoSuchFileException ex) {
            return Optional.empty();
        }
    }

    @Override
    public void deleteAsUser(String matchProjectId, String matchUserId, String url) {
        delete(Optional.of(matchProjectId), Optional.of(matchUserId), url);
    }

    @Override
    public void deleteAsAdmin(String matchProjectId, String url) {
        delete(Optional.of(matchProjectId), Optional.empty(), url);
    }

    @Override
    public void delete(String url) {
        delete(Optional.empty(), Optional.empty(), url);
    }

    @SneakyThrows
    private void delete(Optional<String> matchProjectIdOpt, Optional<String> matchUserIdOpt, String url) {
        Optional<ContentUrl> contentUrlOpt = parseContentUrl(url);
        if (!contentUrlOpt.isPresent()
                || (matchProjectIdOpt.isPresent() && !matchProjectIdOpt.get().equals(contentUrlOpt.get().getProjectId()))
                || (matchUserIdOpt.isPresent() && !matchUserIdOpt.get().equals(contentUrlOpt.get().getUserId()))) {
            return;
        }
        Files.deleteIfExists(resolveKeyToPath(contentUrlOpt.get().getKey()));
    }

    @Override
    @SneakyThrows
    public void deleteProfilePics(String projectId, Collection<String> userIds) {
        for (String userId : userIds) {
            if (!ContentLinks.isSafeSegment(userId)) {
                // Could not have uploaded anything, must not prevent deletion for others
                continue;
            }
            for (ContentType contentType : ContentType.values()) {
                Files.deleteIfExists(resolveKeyToPath(getContentKey(projectId, userId, contentType.getProfilePicFileName())));
            }
        }
    }

    @Override
    @SneakyThrows
    public void deleteProfilePicsExcept(String projectId, String userId, ContentType contentTypeKept) {
        for (ContentType contentType : ContentType.values()) {
            if (contentType != contentTypeKept) {
                Files.deleteIfExists(resolveKeyToPath(getContentKey(projectId, userId, contentType.getProfilePicFileName())));
            }
        }
    }

    @Override
    public void deleteAllForUser(String projectId, String userId) {
        deleteRecursively(resolveKeyToPath(ContentLinks.KEY_PREFIX + safe(projectId) + "/" + safe(userId)));
    }

    @Override
    public void deleteAllForProject(String projectId) {
        deleteRecursively(resolveKeyToPath(ContentLinks.KEY_PREFIX + safe(projectId)));
    }

    @SneakyThrows
    private void deleteRecursively(Path dir) {
        if (!Files.exists(dir)) {
            return;
        }
        try (java.util.stream.Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ex) {
                    log.warn("Failed to delete {}", path, ex);
                }
            });
        }
    }

    @Override
    public Optional<String> signUrl(String matchProjectId, String url) {
        Optional<ContentUrl> contentUrlOpt = parseContentUrl(url);
        if (!contentUrlOpt.isPresent()
                || !matchProjectId.equals(contentUrlOpt.get().getProjectId())) {
            return Optional.empty();
        }
        return Optional.of(signUrl(contentUrlOpt.get()));
    }

    @Override
    public String signUrl(ContentUrl contentUrl) {
        return ContentLinks.signProxyUrl(getSigningKey(), getScheme(), configApp.domain(), contentUrl, config.signedUrlExpiry());
    }

    @Override
    public Optional<ContentUrl> parseContentUrl(String url) {
        return ContentLinks.parse(url, getStoredUrlPrefix(), config.hostname(), configApp.domain(), true);
    }

    private String getStoredUrlPrefix() {
        return getScheme() + "://" + config.hostname() + "/";
    }

    @VisibleForTesting
    public ContentUrl generateContentUrl(String projectId, String userId, ContentType contentType, String fileName) {
        String key = getContentKey(projectId, userId, fileName);
        String url = getStoredUrlPrefix() + key;
        return new ContentUrl(url, key, fileName, null, projectId, userId, contentType);
    }

    private String getContentKey(String projectId, String userId, String fileName) {
        return ContentLinks.KEY_PREFIX + safe(projectId) + "/" + safe(userId) + "/" + safe(fileName);
    }

    private ContentType contentTypeForFileName(String fileName) {
        int dot = fileName.lastIndexOf('.');
        String extension = dot < 0 ? "" : fileName.substring(dot + 1);
        return ContentType.EXTENSION_TO_CONTENT_TYPE.getOrDefault(extension, ContentType.UNKNOWN);
    }

    private Path baseDirPath() {
        return Paths.get(config.baseDir()).toAbsolutePath().normalize();
    }

    /** Resolves a store key to an absolute path, guaranteeing it stays under the base directory. */
    private Path resolveKeyToPath(String key) {
        Path base = baseDirPath();
        Path resolved = base.resolve(key).normalize();
        if (!resolved.startsWith(base)) {
            throw new WebApplicationException(Response.Status.BAD_REQUEST);
        }
        return resolved;
    }

    /** Rejects path segments containing separators or traversal so they can't escape the base dir. */
    private String safe(String segment) {
        if (!ContentLinks.isSafeSegment(segment)) {
            throw new WebApplicationException(Response.Status.BAD_REQUEST);
        }
        return segment;
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(ContentStore.class).to(LocalDiskContentStore.class).asEagerSingleton();
                install(ConfigSystem.configModule(Config.class));
                Multibinder.newSetBinder(binder(), ManagedService.class).addBinding().to(LocalDiskContentStore.class).asEagerSingleton();
            }
        };
    }
}
