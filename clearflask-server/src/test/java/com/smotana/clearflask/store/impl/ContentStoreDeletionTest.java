// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.impl;

import com.amazonaws.services.s3.AmazonS3;
import com.amazonaws.services.s3.model.DeleteObjectsRequest;
import com.amazonaws.services.s3.model.ObjectListing;
import com.amazonaws.services.s3.model.S3ObjectSummary;
import com.google.common.collect.ImmutableList;
import com.smotana.clearflask.store.ContentStore;
import com.smotana.clearflask.store.ContentStore.ContentType;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import javax.ws.rs.WebApplicationException;
import java.io.ByteArrayInputStream;
import java.io.File;

import static com.smotana.clearflask.testutil.InjectUtil.inject;
import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

public class ContentStoreDeletionTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private final LocalDiskContentStore local = new LocalDiskContentStore();
    private final S3ContentStore s3Store = new S3ContentStore();
    private final AmazonS3 s3 = mock(AmazonS3.class);

    @Before
    public void setup() throws Exception {
        LocalDiskContentStore.Config localConfig = mock(LocalDiskContentStore.Config.class);
        when(localConfig.baseDir()).thenReturn(folder.getRoot().getPath());
        when(localConfig.hostname()).thenReturn("content");
        when(localConfig.scheme()).thenReturn("https");
        inject(local, "config", localConfig);
        S3ContentStore.Config s3Config = mock(S3ContentStore.Config.class);
        when(s3Config.bucketName()).thenReturn("bucket");
        inject(s3Store, "config", s3Config);
        inject(s3Store, "s3", s3);
    }

    @Test
    public void localDiskDeletesProfilePicturesOnly() {
        File post = upload("project", "user", "post.jpeg");
        File profilePic = upload("project", "user", "profilepic.gif");
        File otherProfilePic = upload("project", "other", "profilepic.gif");

        local.deleteProfilePics("project", ImmutableList.of("user"));
        assertTrue(post.exists());
        assertFalse(profilePic.exists());
        assertTrue(otherProfilePic.exists());
    }

    @Test
    public void replacedProfilePictureOfOtherTypeIsDeleted() {
        File post = upload("project", "user", "post.jpeg");
        File kept = upload("project", "user", "profilepic.jpeg");
        File replaced = upload("project", "user", "profilepic.gif");
        local.deleteProfilePicsExcept("project", "user", ContentType.JPEG);
        assertTrue(post.exists());
        assertTrue(kept.exists());
        assertFalse(replaced.exists());

        s3Store.deleteProfilePicsExcept("project", "user", ContentType.JPEG);
        verify(s3).deleteObjects(argThat((DeleteObjectsRequest request) -> request.getKeys().stream()
                .noneMatch(key -> kept.getName().equals(key.getKey().substring(key.getKey().lastIndexOf('/') + 1)))
                && request.getKeys().size() == ContentType.values().length - 1));
    }

    @Test
    public void localDiskDeletesOnlyMatchingProject() {
        File deleted = upload("project", "user", "post.jpeg");
        File kept = upload("project2", "user", "post.jpeg");

        local.deleteAllForProject("project");
        local.deleteAllForProject("without-content");
        assertThrows(WebApplicationException.class, () -> local.deleteAllForProject(".."));
        assertFalse(deleted.exists());
        assertTrue(kept.exists());
    }

    @Test
    public void s3SkipsRequestWithoutKeys() {
        ObjectListing listing = mock(ObjectListing.class);
        when(s3.listObjects("bucket", "img/ugc/project/")).thenReturn(listing);
        when(listing.getObjectSummaries()).thenReturn(ImmutableList.of());
        s3Store.deleteAllForProject("project");
        s3Store.deleteProfilePics("project", ImmutableList.of());
        verify(s3, never()).deleteObjects(any());

        S3ObjectSummary summary = new S3ObjectSummary();
        summary.setKey("img/ugc/project/user/post.jpeg");
        when(listing.getObjectSummaries()).thenReturn(ImmutableList.of(summary));
        s3Store.deleteAllForProject("project");
        verify(s3).deleteObjects(argThat((DeleteObjectsRequest request) -> request.getKeys().size() == 1));
    }

    @Test
    public void s3DeletesProfilePictures() {
        s3Store.deleteProfilePics("project", ImmutableList.of("user"));
        verify(s3).deleteObjects(argThat((DeleteObjectsRequest request) -> request.getKeys().stream()
                .anyMatch(key -> "img/ugc/project/user/profilepic.jpeg".equals(key.getKey()))
                && request.getKeys().size() == ContentType.values().length));
    }

    private File upload(String projectId, String userId, String fileName) {
        ContentStore.ContentUrl url = local.upload(projectId, userId, ContentType.JPEG, new ByteArrayInputStream(new byte[]{1}), 1, fileName);
        File file = new File(folder.getRoot(), url.getKey());
        assertTrue(file.exists());
        return file;
    }
}
