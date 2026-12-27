// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.google.inject.AbstractModule;
import com.google.inject.Module;
import com.google.inject.multibindings.Multibinder;
import com.google.inject.name.Names;
import com.smotana.clearflask.api.ContentAdminApi;
import com.smotana.clearflask.api.ContentApi;
import com.kik.config.ice.ConfigSystem;
import com.kik.config.ice.annotations.DefaultValue;
import com.smotana.clearflask.api.model.ContentUploadResponse;
import com.smotana.clearflask.core.image.ImageNormalization;
import com.smotana.clearflask.core.image.ImageNormalization.Image;
import com.smotana.clearflask.security.limiter.Limit;
import com.smotana.clearflask.core.AuthorUpdater;
import com.smotana.clearflask.store.ContentStore;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.Application;
import com.smotana.clearflask.web.security.ExtendedSecurityContext;
import com.smotana.clearflask.web.security.Role;
import lombok.extern.slf4j.Slf4j;
import com.google.common.io.ByteStreams;
import org.apache.commons.io.IOUtils;

import javax.annotation.security.RolesAllowed;
import javax.inject.Inject;
import javax.inject.Singleton;
import javax.ws.rs.NotFoundException;
import javax.ws.rs.Path;
import javax.ws.rs.core.Response;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;

import static com.google.common.base.Preconditions.checkNotNull;

@Slf4j
@Singleton
@Path(Application.RESOURCE_VERSION)
public class ContentResource extends AbstractResource implements ContentApi, ContentAdminApi {

    public interface Config {
        /**
         * Uploads are buffered in memory and decoded; without a cap a single request can exhaust the heap. Matches
         * the largest limit the frontend advertises (profile pictures allow 20MB, editor images 10MB).
         */
        @DefaultValue("20971520")
        long maxUploadBytes();
    }

    @Inject
    private Config config;
    @Inject
    private ContentStore contentStore;
    @Inject
    private ImageNormalization imageNormalization;
    @Inject
    private UserStore userStore;
    @Inject
    private AuthorUpdater authorUpdater;

    @Limit(requiredPermits = 1)
    @Override
    public void contentProxy(
            String projectId,
            String userId,
            String object,
            String xAmzSecurityToken,
            String xAmzAlgorithm,
            String xAmzDate,
            String xAmzSignedHeaders,
            String xAmzExpires,
            String xAmzCredential,
            String xAmzSignature) {
        contentStore.proxy(projectId, userId, object, xAmzSecurityToken, xAmzAlgorithm, xAmzDate, xAmzSignedHeaders, xAmzExpires, xAmzCredential, xAmzSignature);
        throw new NotFoundException();
    }

    @RolesAllowed({Role.PROJECT_USER})
    @Limit(requiredPermits = 30, challengeAfter = 20)
    @Override
    public ContentUploadResponse contentUpload(String projectId, InputStream body) {
        String userId = getExtendedPrincipal()
                .flatMap(ExtendedSecurityContext.ExtendedPrincipal::getAuthenticatedUserSessionOpt)
                .map(UserStore.UserSession::getUserId)
                .get();

        return new ContentUploadResponse(doUpload(projectId, userId, body));
    }

    @RolesAllowed({Role.PROJECT_ADMIN_ACTIVE, Role.PROJECT_MODERATOR_ACTIVE})
    @Limit(requiredPermits = 5, challengeAfter = 100)
    @Override
    public ContentUploadResponse contentUploadAsAdmin(String projectId, String authorId, InputStream body) {
        return new ContentUploadResponse(doUpload(projectId, authorId, body));
    }

    @RolesAllowed({Role.PROJECT_USER})
    @Limit(requiredPermits = 30, challengeAfter = 20)
    @Override
    public ContentUploadResponse profilepicUpload(String projectId, InputStream body) {
        String userId = getExtendedPrincipal()
                .flatMap(ExtendedSecurityContext.ExtendedPrincipal::getAuthenticatedUserSessionOpt)
                .map(UserStore.UserSession::getUserId)
                .get();

        return new ContentUploadResponse(uploadProfilePic(projectId, userId, body));
    }

    @RolesAllowed({Role.PROJECT_ADMIN_ACTIVE, Role.PROJECT_MODERATOR_ACTIVE})
    @Limit(requiredPermits = 5, challengeAfter = 100)
    @Override
    public ContentUploadResponse profilepicUploadAsAdmin(String projectId, String userId, InputStream body) {
        return new ContentUploadResponse(uploadProfilePic(projectId, userId, body));
    }

    private String uploadProfilePic(String projectId, String userId, InputStream body) {
        // Normalize with smaller dimensions for profile pictures (250x250)
        Image imageNormalized = normalizeImageWithSize(projectId, body, 250.0, 250.0);
        ContentStore.ContentType contentType = checkNotNull(
                ContentStore.ContentType.MEDIA_TYPE_TO_CONTENT_TYPE.get(imageNormalized.getMediaType()));

        // Upload with deterministic filename for profile picture
        String fileName = contentType.getProfilePicFileName();
        String signedUrl = contentStore.uploadAndSign(
                projectId,
                userId,
                contentType,
                new ByteArrayInputStream(imageNormalized.getData()),
                imageNormalized.getData().length,
                fileName);

        // Update user profile with pic type and URL
        UserStore.UserModel user = userStore.updateUser(projectId, userId, com.smotana.clearflask.api.model.UserUpdate.builder()
                .pic("uploaded")
                .picUrl(signedUrl)
                .build()).getUser();
        try {
            // Posts and comments may still refer to a previous picture of another type
            contentStore.deleteProfilePicsExcept(projectId, userId, contentType);
        } catch (Exception ex) {
            log.warn("Failed to delete previous profile picture of user {} in project {}", userId, projectId, ex);
        }
        authorUpdater.onUserUpdated(user);

        return signedUrl;
    }

    private String doUpload(String projectId, String authorId, InputStream body) {
        Image imageNormalized = normalizeImage(projectId, body);
        String signedUrl = contentStore.uploadAndSign(
                projectId,
                authorId,
                checkNotNull(ContentStore.ContentType.MEDIA_TYPE_TO_CONTENT_TYPE.get(imageNormalized.getMediaType())),
                new ByteArrayInputStream(imageNormalized.getData()),
                imageNormalized.getData().length);
        return signedUrl;
    }

    private Image normalizeImage(String projectId, InputStream body) {
        return imageNormalization.normalize(projectId, readBounded(body));
    }

    private Image normalizeImageWithSize(String projectId, InputStream body, double maxWidth, double maxHeight) {
        return imageNormalization.normalize(projectId, readBounded(body), maxWidth, maxHeight);
    }

    private byte[] readBounded(InputStream body) {
        long max = config.maxUploadBytes();
        byte[] imgBytes;
        try (body) {
            imgBytes = IOUtils.toByteArray(ByteStreams.limit(body, max + 1));
        } catch (IOException ex) {
            throw new ApiException(Response.Status.UNSUPPORTED_MEDIA_TYPE, "Corrrupted data", ex);
        }
        if (imgBytes.length > max) {
            throw new ApiException(Response.Status.REQUEST_ENTITY_TOO_LARGE, "Image is too large, must be at most " + (max / 1024 / 1024) + "MB");
        }
        return imgBytes;
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(ContentResource.class);
                install(ConfigSystem.configModule(Config.class));
                Multibinder.newSetBinder(binder(), Object.class, Names.named(Application.RESOURCE_NAME)).addBinding()
                        .to(ContentResource.class);
            }
        };
    }
}
