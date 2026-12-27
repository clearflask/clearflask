// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.impl;

import com.amazonaws.auth.AWSStaticCredentialsProvider;
import com.amazonaws.auth.BasicAWSCredentials;
import com.amazonaws.client.builder.AwsClientBuilder;
import com.amazonaws.services.s3.AmazonS3;
import com.amazonaws.services.s3.AmazonS3ClientBuilder;
import com.google.common.util.concurrent.Service;
import com.google.inject.Guice;
import com.google.inject.multibindings.Multibinder;
import com.smotana.clearflask.core.ManagedService;
import com.smotana.clearflask.web.Application;
import org.junit.Test;

import java.time.Duration;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

public class S3ContentStoreUrlTest {

    @Test(timeout = 30_000L)
    public void testDocumentedHostnameMatchesSignedUrls() {
        assertFalse(isMismatch("us-east-1", "https", "my-bucket.s3.amazonaws.com"));
        assertFalse(isMismatch("eu-west-1", "https", "my-bucket.s3.eu-west-1.amazonaws.com"));
        // Links are recognized with either scheme
        assertFalse(isMismatch("us-east-1", "http", "my-bucket.s3.amazonaws.com"));
    }

    @Test(timeout = 30_000L)
    public void testMismatchIsNoticed() {
        assertTrue(isMismatch("us-east-1", "https", "other-bucket.s3.amazonaws.com"));
        assertTrue(isMismatch("eu-west-1", "https", "my-bucket.s3.amazonaws.com"));
    }

    @Test(timeout = 30_000L)
    public void testDocumentedGoogleCloudStorageHostname() {
        AmazonS3 s3 = client().withEndpointConfiguration(
                new AwsClientBuilder.EndpointConfiguration("https://storage.googleapis.com", "auto")).build();
        assertFalse(isMismatch(s3, "https", "my-bucket.storage.googleapis.com"));
        assertTrue(isMismatch(s3, "https", "storage.googleapis.com/my-bucket"));
    }

    private AmazonS3ClientBuilder client() {
        return AmazonS3ClientBuilder.standard()
                .withCredentials(new AWSStaticCredentialsProvider(new BasicAWSCredentials("key", "secret")));
    }

    private boolean isMismatch(String region, String scheme, String hostname) {
        return isMismatch(client().withRegion(region).build(), scheme, hostname);
    }

    private boolean isMismatch(AmazonS3 s3, String scheme, String hostname) {
        S3ContentStore.Config config = mock(S3ContentStore.Config.class);
        when(config.scheme()).thenReturn(scheme);
        when(config.hostname()).thenReturn(hostname);
        when(config.bucketName()).thenReturn("my-bucket");
        when(config.presignedUrlExpiry()).thenReturn(Duration.ofHours(1));
        return Guice.createInjector(binder -> {
            Multibinder.newSetBinder(binder, ManagedService.class);
            Multibinder.newSetBinder(binder, Service.class);
            binder.bind(AmazonS3.class).toInstance(s3);
            binder.bind(S3ContentStore.Config.class).toInstance(config);
            binder.bind(Application.Config.class).toInstance(mock(Application.Config.class));
        }).getInstance(S3ContentStore.class).warnIfSignedUrlsAreNotRecognized();
    }
}
