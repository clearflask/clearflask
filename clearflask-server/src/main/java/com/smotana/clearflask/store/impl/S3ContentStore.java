// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.impl;

import com.amazonaws.HttpMethod;
import com.amazonaws.SdkClientException;
import com.amazonaws.services.s3.AmazonS3;
import com.amazonaws.services.s3.Headers;
import com.amazonaws.services.s3.model.AmazonS3Exception;
import com.amazonaws.services.s3.model.DeleteObjectsRequest;
import com.amazonaws.services.s3.model.ObjectListing;
import com.amazonaws.services.s3.model.ObjectMetadata;
import com.amazonaws.services.s3.model.S3Object;
import com.amazonaws.services.s3.model.S3ObjectSummary;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.Iterables;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.Module;
import com.google.inject.multibindings.Multibinder;
import com.kik.config.ice.ConfigSystem;
import com.kik.config.ice.annotations.DefaultValue;
import com.smotana.clearflask.core.ManagedService;
import com.smotana.clearflask.store.ContentStore;
import com.smotana.clearflask.util.IdUtil;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.Application;
import lombok.extern.slf4j.Slf4j;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.client.utils.HttpClientUtils;
import org.apache.http.config.RegistryBuilder;
import org.apache.http.conn.socket.ConnectionSocketFactory;
import org.apache.http.conn.socket.PlainConnectionSocketFactory;
import org.apache.http.conn.ssl.SSLConnectionSocketFactory;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.impl.client.HttpClientBuilder;
import org.apache.http.impl.conn.BasicHttpClientConnectionManager;
import org.apache.http.impl.conn.SystemDefaultDnsResolver;
import org.elasticsearch.common.Strings;

import javax.ws.rs.NotFoundException;
import javax.ws.rs.WebApplicationException;
import javax.ws.rs.core.Response;
import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collection;
import java.util.Date;
import java.util.Optional;
import java.util.stream.Collectors;

@Slf4j
public class S3ContentStore extends ManagedService implements ContentStore {

    private static final int DELETE_OBJECTS_MAX_SIZE = 1000;
    /** Kept next to the content, outside of {@link ContentLinks#KEY_PREFIX}, so links survive a restart without configuration. */
    private static final String SIGNING_KEY_OBJECT = ".url-signing-key";
    private static final Duration SIGNING_KEY_RELOAD_PERIOD = Duration.ofMinutes(5);
    private static final Duration SIGNING_KEY_RELOAD_PERIOD_MIN = Duration.ofSeconds(10);

    public interface Config {
        @DefaultValue("clearflask-upload.s3.amazonaws.com")
        String hostname();

        @DefaultValue("https")
        String scheme();

        @DefaultValue("clearflask-upload")
        String bucketName();

        @DefaultValue("false")
        boolean createBucket();

        @DefaultValue("PT3H")
        Duration presignedUrlExpiry();

        @DefaultValue("false")
        boolean proxyEnabled();

        /**
         * Used for localstack where "*.localstack.cloud" needs to be resolved to "localstack"
         */
        @DefaultValue("")
        String proxyResolveTo();
    }

    @Inject
    private Application.Config configApp;
    @Inject
    private Config config;
    @Inject
    private AmazonS3 s3;

    @VisibleForTesting
    byte[] signingKey;
    /** Otherwise it is only known to this server */
    private boolean isSigningKeyStored;
    @VisibleForTesting
    Instant signingKeyLoadedAt = Instant.MIN;

    @Override
    protected void serviceStart() throws Exception {
        if (config.createBucket()) {
            s3.createBucket(config.bucketName());
        }
        warnIfSignedUrlsAreNotRecognized();
    }

    /** Images are dropped from content unless the configured hostname matches the links S3 generates. */
    @VisibleForTesting
    boolean warnIfSignedUrlsAreNotRecognized() {
        if (config.proxyEnabled()) {
            // Links lead to our own domain
            return false;
        }
        String signedUrl;
        try {
            signedUrl = signUrl(generateContentUrl("project", "user", ContentType.JPEG, "check.jpeg"));
        } catch (Exception ex) {
            log.warn("Could not verify the S3 hostname setting", ex);
            return false;
        }
        if (parseContentUrl(signedUrl).isPresent()) {
            return false;
        }
        URI signedUri = URI.create(signedUrl);
        log.error("Uploaded images will not be shown: S3 links lead to {} but the configured hostname is {}",
                signedUri.getRawAuthority(), config.hostname());
        return true;
    }

    /** Only for links to our proxy. Loaded on first use as Guice starts a different instance of this class than the one it injects. */
    private byte[] getSigningKey() {
        return getSigningKey(SIGNING_KEY_RELOAD_PERIOD);
    }

    /**
     * Loaded again from time to time, as another server may have stored a different key at the same time or storing it
     * may have failed.
     */
    private byte[] getSigningKey(Duration maxAge) {
        synchronized (this) {
            if (signingKey == null) {
                signingKey = ContentLinks.generateSigningKey();
                reloadSigningKey();
                return signingKey;
            }
            if (Instant.now().isBefore(signingKeyLoadedAt.plus(isSigningKeyStored ? maxAge : SIGNING_KEY_RELOAD_PERIOD_MIN))) {
                return signingKey;
            }
            // Others keep using the current key in the meantime
            signingKeyLoadedAt = Instant.now();
        }
        return reloadSigningKey();
    }

    private byte[] reloadSigningKey() {
        Optional<byte[]> storedKeyOpt = loadOrStoreSigningKey(signingKey);
        synchronized (this) {
            storedKeyOpt.ifPresent(storedKey -> {
                signingKey = storedKey;
                isSigningKeyStored = true;
            });
            signingKeyLoadedAt = Instant.now();
            return signingKey;
        }
    }

    /**
     * @param key To be stored if there is none yet
     */
    private Optional<byte[]> loadOrStoreSigningKey(byte[] key) {
        try {
            Optional<byte[]> storedKeyOpt = loadSigningKey();
            if (storedKeyOpt.isEmpty()) {
                ObjectMetadata metadata = new ObjectMetadata();
                metadata.setContentLength(key.length);
                s3.putObject(config.bucketName(), SIGNING_KEY_OBJECT, new ByteArrayInputStream(key), metadata);
                // Another server may have stored its own at the same time
                storedKeyOpt = loadSigningKey();
            }
            if (storedKeyOpt.isPresent()) {
                return storedKeyOpt;
            }
            log.warn("Failed to read back content signing key, will retry");
        } catch (IOException | SdkClientException ex) {
            log.warn("Failed to load or store content signing key, will retry", ex);
        }
        return Optional.empty();
    }

    private Optional<byte[]> loadSigningKey() throws IOException {
        try (S3Object keyObject = s3.getObject(config.bucketName(), SIGNING_KEY_OBJECT)) {
            return Optional.of(keyObject.getObjectContent().readAllBytes())
                    .filter(key -> key.length == ContentLinks.SIGNING_KEY_BYTES);
        } catch (AmazonS3Exception ex) {
            // Without a permission to list the bucket, a missing object is reported as forbidden
            if (ex.getStatusCode() == 404 || ex.getStatusCode() == 403) {
                return Optional.empty();
            }
            throw ex;
        }
    }

    @Override
    public String getScheme() {
        return config.scheme();
    }

    @Override
    public ContentUrl upload(String projectId, String userId, ContentType contentType, InputStream inputStream, int length) {
        return upload(projectId, userId, contentType, inputStream, length,
                IdUtil.randomId()  + "." + contentType.getExtension());
    }

    @Override
    public ContentUrl upload(String projectId, String userId, ContentType contentType, InputStream inputStream, int length, String fileName) {
        ContentUrl contentUrl = generateContentUrl(projectId, userId, contentType, fileName);
        ObjectMetadata metadata = new ObjectMetadata();
        metadata.setContentType(contentType.getMediaType());
        metadata.setContentLength(length);
        s3.putObject(config.bucketName(), contentUrl.getKey(), inputStream, metadata);
        return contentUrl;
    }

    @Override
    public String uploadAndSign(String projectId, String userId, ContentType contentType, InputStream inputStream, int length) {
        ContentUrl contentUrl = upload(projectId, userId, contentType, inputStream, length);
        return signUrl(contentUrl);
    }

    @Override
    public String uploadAndSign(String projectId, String userId, ContentType contentType, InputStream inputStream, int length, String fileName) {
        ContentUrl contentUrl = upload(projectId, userId, contentType, inputStream, length, fileName);
        return signUrl(contentUrl);
    }

    @Override
    public void proxy(String projectId, String userId, String object, String xAmzSecurityToken, String xAmzAlgorithm, String xAmzDate, String xAmzSignedHeaders, String xAmzExpires, String xAmzCredential, String xAmzSignature) throws WebApplicationException {
        if (!config.proxyEnabled()) {
            log.debug("Not enabled, skipping");
            throw new NotFoundException();
        }
        for (String segment : new String[]{projectId, userId, object}) {
            if (!ContentLinks.isSafeSegment(segment)) {
                throw new NotFoundException();
            }
        }
        // Not left to the upstream, LocalStack accepts any signature
        if (!ContentLinks.isSignatureValid(getSigningKey(), projectId, userId, object, xAmzDate, xAmzExpires, xAmzSignature)
                // May have been signed by another server
                && !ContentLinks.isSignatureValid(getSigningKey(SIGNING_KEY_RELOAD_PERIOD_MIN), projectId, userId, object, xAmzDate, xAmzExpires, xAmzSignature)) {
            throw new WebApplicationException(Response.Status.FORBIDDEN);
        }
        HttpClientBuilder clientBuilder = HttpClientBuilder.create();
        if (!Strings.isNullOrEmpty(config.proxyResolveTo())) {
            clientBuilder.setConnectionManager(new BasicHttpClientConnectionManager(RegistryBuilder.<ConnectionSocketFactory>create()
                    .register("http", PlainConnectionSocketFactory.getSocketFactory())
                    .register("https", SSLConnectionSocketFactory.getSocketFactory()).build(),
                    null, null, new SystemDefaultDnsResolver() {
                @Override
                public InetAddress[] resolve(final String host) throws UnknownHostException {
                    if (config.hostname().split(":")[0].equalsIgnoreCase(host)) {
                        log.trace("Proxy resolving {} to {}", host, config.proxyResolveTo());
                        return super.resolve(config.proxyResolveTo());
                    } else {
                        log.debug("Proxy NOT resolving {} to {}", host, config.proxyResolveTo());
                        return super.resolve(host);
                    }
                }
            }
            ));
        }
        CloseableHttpClient client = clientBuilder.build();
        CloseableHttpResponse response = null;
        boolean isStreaming = false;
        try {
            String key = getContentKey(projectId, userId, object);
            HttpGet request = new HttpGet(new URI(getContentUrl(key) + "?" + presignUrl(key).getRawQuery()));
            log.trace("Proxying to url {}", request.getURI());
            response = client.execute(request);
            if (response.getStatusLine().getStatusCode() < 200
                    || response.getStatusLine().getStatusCode() > 299) {
                log.info("Failed to proxy content with {} projectId {} userId {} object {}",
                        response.getStatusLine().getStatusCode(), projectId, userId, object);
                throw new WebApplicationException(Response.Status.NOT_FOUND);
            }
            // Closed by whoever writes the response
            InputStream content = new ProxiedInputStream(response.getEntity().getContent(), response, client);
            Response.ResponseBuilder responseBuilder = Response
                    .status(response.getStatusLine().getStatusCode())
                    .entity(content)
                    .header(Headers.CONTENT_TYPE, response.getEntity().getContentType().getValue())
                    .header(Headers.CONTENT_ENCODING, response.getEntity().getContentEncoding());
            if (response.getEntity().getContentLength() >= 0) {
                responseBuilder.header(Headers.CONTENT_LENGTH, response.getEntity().getContentLength());
            }
            Response proxiedResponse = responseBuilder.build();
            isStreaming = true;
            throw new WebApplicationException(proxiedResponse);
        } catch (IOException | URISyntaxException ex) {
            throw new ApiException(Response.Status.NOT_FOUND, ex);
        } finally {
            if (!isStreaming) {
                HttpClientUtils.closeQuietly(response);
                HttpClientUtils.closeQuietly(client);
            }
        }
    }

    /** Closes the connection along with the stream */
    private static class ProxiedInputStream extends FilterInputStream {
        private final CloseableHttpResponse response;
        private final CloseableHttpClient client;

        private ProxiedInputStream(InputStream content, CloseableHttpResponse response, CloseableHttpClient client) {
            super(content);
            this.response = response;
            this.client = client;
        }

        @Override
        public void close() throws IOException {
            // Not closing the content itself, which would first read what is left of it
            try {
                response.close();
            } finally {
                client.close();
            }
        }
    }

    @Override
    public Optional<InputStream> read(ContentUrl contentUrl) {
        if (!contentUrl.isValidName()) {
            return Optional.empty();
        }
        try {
            return Optional.of(s3.getObject(config.bucketName(), contentUrl.getKey()).getObjectContent());
        } catch (AmazonS3Exception ex) {
            if (ex.getStatusCode() == Response.Status.NOT_FOUND.getStatusCode()) {
                return Optional.empty();
            }
            throw ex;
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

    private void delete(Optional<String> matchProjectIdOpt, Optional<String> matchUserIdOpt, String url) {
        Optional<ContentUrl> contentUrlOpt = parseContentUrl(url);
        if (!contentUrlOpt.isPresent()
                || (matchProjectIdOpt.isPresent() && !matchProjectIdOpt.get().equals(contentUrlOpt.get().getProjectId()))
                || (matchUserIdOpt.isPresent() && !matchUserIdOpt.get().equals(contentUrlOpt.get().getUserId()))) {
            return;
        }
        s3.deleteObject(config.bucketName(), contentUrlOpt.get().getKey());
    }

    @Override
    public void deleteProfilePics(String projectId, Collection<String> userIds) {
        Iterables.partition(userIds.stream()
                        .flatMap(userId -> Arrays.stream(ContentType.values())
                                .map(contentType -> getContentKey(projectId, userId, contentType.getProfilePicFileName())))
                        .collect(Collectors.toList()), DELETE_OBJECTS_MAX_SIZE)
                .forEach(keys -> s3.deleteObjects(new DeleteObjectsRequest(config.bucketName())
                        .withKeys(keys.toArray(String[]::new))));
    }

    @Override
    public void deleteProfilePicsExcept(String projectId, String userId, ContentType contentTypeKept) {
        s3.deleteObjects(new DeleteObjectsRequest(config.bucketName())
                .withKeys(Arrays.stream(ContentType.values())
                        .filter(contentType -> contentType != contentTypeKept)
                        .map(contentType -> getContentKey(projectId, userId, contentType.getProfilePicFileName()))
                        .toArray(String[]::new)));
    }

    @Override
    public void deleteAllForUser(String projectId, String userId) {
        deleteAllForPrefix(ContentLinks.KEY_PREFIX + projectId + "/" + userId + "/");
    }

    @Override
    public void deleteAllForProject(String projectId) {
        deleteAllForPrefix(ContentLinks.KEY_PREFIX + projectId + "/");
    }

    private void deleteAllForPrefix(String prefix) {
        ObjectListing objectListing = s3.listObjects(config.bucketName(), prefix);
        while (true) {
            // S3 rejects a request without any keys
            if (!objectListing.getObjectSummaries().isEmpty()) {
                s3.deleteObjects(new DeleteObjectsRequest(config.bucketName())
                        .withKeys(objectListing.getObjectSummaries().stream()
                                .map(S3ObjectSummary::getKey)
                                .toArray(String[]::new)));
            }
            if (objectListing.isTruncated()) {
                objectListing = s3.listNextBatchOfObjects(objectListing);
            } else {
                break;
            }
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
        return config.proxyEnabled()
                ? ContentLinks.signProxyUrl(getSigningKey(), config.scheme(), configApp.domain(), contentUrl, config.presignedUrlExpiry())
                : presignUrl(contentUrl.getKey()).toString();
    }

    private URI presignUrl(String key) {
        return URI.create(s3.generatePresignedUrl(
                config.bucketName(),
                key,
                Date.from(Instant.now().plus(config.presignedUrlExpiry())),
                HttpMethod.GET).toString());
    }

    @Override
    public Optional<ContentUrl> parseContentUrl(String url) {
        return ContentLinks.parse(url, getContentUrl(""), config.hostname(), configApp.domain(), config.proxyEnabled());
    }

    @VisibleForTesting
    public ContentUrl generateContentUrl(String projectId, String userId, ContentType contentType, String fileName) {
        String key = getContentKey(projectId, userId, fileName);
        String url = getContentUrl(key);

        return new ContentUrl(url, key, fileName, null, projectId, userId, contentType);
    }

    private String getContentKey(String projectId, String userId, String fileName) {
        return ContentLinks.KEY_PREFIX + projectId + "/" + userId + "/" + fileName;
    }

    private String getContentUrl(String path) {
        return config.scheme() + "://" + config.hostname() + "/" + path;
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(ContentStore.class).to(S3ContentStore.class).asEagerSingleton();
                install(ConfigSystem.configModule(Config.class));
                Multibinder.newSetBinder(binder(), ManagedService.class).addBinding().to(S3ContentStore.class).asEagerSingleton();
            }
        };
    }
}
