// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store;

import com.google.common.collect.ImmutableMap;
import lombok.NonNull;
import lombok.Value;

import javax.ws.rs.WebApplicationException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.Collection;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Stream;

public interface ContentStore {

    String getScheme();

    ContentUrl upload(String projectId, String userId, ContentType contentType, InputStream inputStream, int length);

    ContentUrl upload(String projectId, String userId, ContentType contentType, InputStream inputStream, int length, String fileName);

    String uploadAndSign(String projectId, String userId, ContentType contentType, InputStream inputStream, int length);

    String uploadAndSign(String projectId, String userId, ContentType contentType, InputStream inputStream, int length, String fileName);

    /**
     * Throws a WebApplicationException with proxied response
     */
    void proxy(
            String projectId,
            String userId,
            String object,
            String xAmzSecurityToken,
            String xAmzAlgorithm,
            String xAmzDate,
            String xAmzSignedHeaders,
            String xAmzExpires,
            String xAmzCredential,
            String xAmzSignature) throws WebApplicationException;

    /**
     * @return Content to be closed by the caller, empty if it no longer exists
     */
    Optional<InputStream> read(ContentUrl contentUrl);

    void deleteAsUser(String matchProjectId, String matchUserId, String url);

    void deleteAsAdmin(String matchProjectId, String url);

    void delete(String url);

    /**
     * Deletes only profile pictures, images uploaded by the users may still be shown in their posts and comments.
     */
    void deleteProfilePics(String projectId, Collection<String> userIds);

    /** Deletes a picture of another type that was replaced. */
    void deleteProfilePicsExcept(String projectId, String userId, ContentType contentType);

    void deleteAllForUser(String projectId, String userId);

    void deleteAllForProject(String projectId);

    Optional<String> signUrl(String matchProjectId, String url);

    String signUrl(ContentUrl contentUrl);

    Optional<ContentUrl> parseContentUrl(String url);

    enum ContentType {
        JPEG("image/jpeg", "jpeg"),
        GIF("image/gif", "gif"),
        UNKNOWN("application/octet-stream", "dat");

        String mediaType;
        String extension;

        ContentType(String mediaType, String extension) {
            this.mediaType = mediaType;
            this.extension = extension;
        }

        public String getMediaType() {
            return mediaType;
        }

        public String getExtension() {
            return extension;
        }

        public String getProfilePicFileName() {
            return "profilepic." + extension;
        }

        public static final ImmutableMap<String, ContentType> EXTENSION_TO_CONTENT_TYPE = Arrays.stream(ContentType.class.getEnumConstants())
                .collect(ImmutableMap.toImmutableMap(ContentType::getExtension, e -> e));
        public static final ImmutableMap<String, ContentType> MEDIA_TYPE_TO_CONTENT_TYPE = Arrays.stream(ContentType.class.getEnumConstants())
                .collect(ImmutableMap.toImmutableMap(ContentType::getMediaType, e -> e));
    }

    @Value
    class ContentUrl {
        @NonNull
        String url;
        @NonNull
        String key;
        @NonNull
        String fileName;
        String query;
        @NonNull
        String projectId;
        @NonNull
        String userId;
        @NonNull
        ContentType contentType;

        /**
         * Links are user supplied and may contain names that no upload ever has, including ones the storage cannot
         * handle.
         */
        public boolean isValidName() {
            return Stream.of(projectId, userId, fileName)
                    .allMatch(segment -> segment.length() <= NAME_MAX_LENGTH && NAME_PATTERN.matcher(segment).matches());
        }

        private static final int NAME_MAX_LENGTH = 255;
        private static final Pattern NAME_PATTERN = Pattern.compile("(?!\\.{1,2}$)[A-Za-z0-9._:-]+");
    }
}
