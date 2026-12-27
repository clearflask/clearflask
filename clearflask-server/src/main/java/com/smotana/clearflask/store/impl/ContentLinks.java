// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.impl;

import com.amazonaws.auth.internal.SignerConstants;
import com.google.common.io.BaseEncoding;
import com.smotana.clearflask.store.ContentStore.ContentType;
import com.smotana.clearflask.store.ContentStore.ContentUrl;
import com.smotana.clearflask.web.Application;
import lombok.SneakyThrows;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Links to uploaded content, shared by content stores. */
final class ContentLinks {

    static final String KEY_PREFIX = "img/ugc/";
    static final int SIGNING_KEY_BYTES = 32;

    /** Reject anything that could escape the directory or point a proxied request elsewhere. */
    private static final Pattern SAFE_SEGMENT = Pattern.compile("(?!\\.{1,2}$)[A-Za-z0-9._:-]+");
    private static final String PATH_MATCHER = "(?<fileName>[^/?]+\\.[^.?]+)(?<query>\\?[^#]*)?$";
    private static final Pattern STORED_URL_MATCHER = Pattern.compile("^https?://(?<domain>[^/]+)/" + KEY_PREFIX + "(?<projectId>[^/]+)/(?<userId>[^/]+)/" + PATH_MATCHER);
    private static final Pattern PROXY_URL_MATCHER = Pattern.compile("^https?://(?<domain>[^/]+)/api" + Application.RESOURCE_VERSION + "/project/(?<projectId>[^/]+)/content/proxy/userId/(?<userId>[^/]+)/file/" + PATH_MATCHER);
    private static final int DECODE_ATTEMPTS_MAX = 5;

    private static final String HMAC_SHA256 = "HmacSHA256";
    private static final DateTimeFormatter SIGN_DATE_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);

    private ContentLinks() {
        // Disable instantiation
    }

    static boolean isSafeSegment(String segment) {
        return segment != null && SAFE_SEGMENT.matcher(segment).matches();
    }

    /**
     * Links are stored in content as they were returned by the upload. An install may since have moved to another domain
     * or between HTTP and HTTPS, so a proxy link is recognized on any domain. Being only ever signed again for this
     * install, it gives no access beyond the content of its project.
     */
    static Optional<ContentUrl> parse(String url, String storedUrlPrefix, String storedDomain, String proxyDomain, boolean isProxyEnabled) {
        String parsedUrl = url;
        Matcher matcher = STORED_URL_MATCHER.matcher(url);
        if (matcher.matches()) {
            if (!storedDomain.equals(matcher.group("domain"))) {
                return Optional.empty();
            }
        } else {
            matcher = PROXY_URL_MATCHER.matcher(url);
            if (!isProxyEnabled || !matcher.matches()) {
                return Optional.empty();
            }
            if (!proxyDomain.equals(matcher.group("domain"))) {
                parsedUrl = null;
            }
        }
        String projectId = decode(matcher.group("projectId"));
        String userId = decode(matcher.group("userId"));
        String fileName = decode(matcher.group("fileName"));
        if (!isSafeSegment(projectId) || !isSafeSegment(userId) || !isSafeSegment(fileName)) {
            return Optional.empty();
        }
        String key = KEY_PREFIX + projectId + "/" + userId + "/" + fileName;
        return Optional.of(new ContentUrl(
                // Never lead back to another domain
                parsedUrl != null ? parsedUrl : storedUrlPrefix + key,
                key,
                fileName,
                matcher.group("query"),
                projectId,
                userId,
                ContentType.EXTENSION_TO_CONTENT_TYPE.getOrDefault(fileName.substring(fileName.lastIndexOf('.') + 1), ContentType.UNKNOWN)));
    }

    /** Presigned S3 links are encoded, and may have been encoded again every time they were stored and signed again. */
    private static String decode(String segment) {
        for (int i = 0; i < DECODE_ATTEMPTS_MAX && segment.contains("%"); i++) {
            try {
                segment = URLDecoder.decode(segment.replace("+", "%2B"), StandardCharsets.UTF_8);
            } catch (IllegalArgumentException ex) {
                break;
            }
        }
        return segment;
    }

    static byte[] generateSigningKey() {
        byte[] key = new byte[SIGNING_KEY_BYTES];
        new SecureRandom().nextBytes(key);
        return key;
    }

    /**
     * Same as S3 presigned URLs, the link expires and its signature is carried in the same query parameters.
     */
    @SneakyThrows
    static String signProxyUrl(byte[] signingKey, String scheme, String domain, ContentUrl contentUrl, Duration expiry) {
        // Same link within the hour so that browsers can reuse already loaded images
        Instant signedAt = Instant.now().truncatedTo(ChronoUnit.HOURS);
        String date = SIGN_DATE_FORMAT.format(signedAt);
        String expires = Long.toString(expiry.plusHours(1).getSeconds());
        String signature = sign(signingKey, contentUrl.getProjectId(), contentUrl.getUserId(), contentUrl.getFileName(), date, expires);
        return new URI(
                scheme,
                domain,
                "/api" + Application.RESOURCE_VERSION + "/project/" + contentUrl.getProjectId() + "/content/proxy/userId/" + contentUrl.getUserId() + "/file/" + contentUrl.getFileName(),
                SignerConstants.X_AMZ_DATE + "=" + date
                        + "&" + SignerConstants.X_AMZ_EXPIRES + "=" + expires
                        + "&" + SignerConstants.X_AMZ_SIGNATURE + "=" + signature,
                null)
                .toString();
    }

    static boolean isSignatureValid(byte[] signingKey, String projectId, String userId, String fileName, String date, String expires, String signature) {
        if (date == null || expires == null || signature == null
                || !MessageDigest.isEqual(
                sign(signingKey, projectId, userId, fileName, date, expires).getBytes(StandardCharsets.UTF_8),
                signature.getBytes(StandardCharsets.UTF_8))) {
            return false;
        }
        // Signed by us, so the format is known to be valid
        return Instant.now().isBefore(SIGN_DATE_FORMAT.parse(date, Instant::from).plusSeconds(Long.parseLong(expires)));
    }

    @SneakyThrows
    private static String sign(byte[] signingKey, String projectId, String userId, String fileName, String date, String expires) {
        Mac mac = Mac.getInstance(HMAC_SHA256);
        mac.init(new SecretKeySpec(signingKey, HMAC_SHA256));
        return BaseEncoding.base16().lowerCase().encode(mac.doFinal(
                String.join("\n", projectId, userId, fileName, date, expires).getBytes(StandardCharsets.UTF_8)));
    }
}
