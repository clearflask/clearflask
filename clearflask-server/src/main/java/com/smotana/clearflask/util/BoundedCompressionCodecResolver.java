// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.util;

import com.google.common.io.ByteStreams;
import io.jsonwebtoken.CompressionCodec;
import io.jsonwebtoken.CompressionCodecResolver;
import io.jsonwebtoken.CompressionException;
import io.jsonwebtoken.Header;
import io.jsonwebtoken.impl.compression.DefaultCompressionCodecResolver;
import lombok.RequiredArgsConstructor;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

/**
 * Limits how large a JWT payload may inflate to. The parser inflates the payload before it checks the signature, so
 * the content is untrusted at that point.
 */
public class BoundedCompressionCodecResolver implements CompressionCodecResolver {

    private static final int MAX_INFLATED_BYTES = 64 * 1024;

    private final CompressionCodecResolver delegate = new DefaultCompressionCodecResolver();

    @Override
    public CompressionCodec resolveCompressionCodec(Header header) {
        CompressionCodec codec = delegate.resolveCompressionCodec(header);
        return codec == null ? null : new BoundedCompressionCodec(codec);
    }

    @RequiredArgsConstructor
    private static class BoundedCompressionCodec implements CompressionCodec {
        private final CompressionCodec delegate;

        @Override
        public String getAlgorithmName() {
            return delegate.getAlgorithmName();
        }

        @Override
        public byte[] compress(byte[] payload) {
            return delegate.compress(payload);
        }

        @Override
        public byte[] decompress(byte[] compressed) {
            byte[] inflated;
            try (InputStream in = "GZIP".equalsIgnoreCase(getAlgorithmName())
                    ? new GZIPInputStream(new ByteArrayInputStream(compressed))
                    : new InflaterInputStream(new ByteArrayInputStream(compressed))) {
                inflated = ByteStreams.toByteArray(ByteStreams.limit(in, MAX_INFLATED_BYTES + 1L));
            } catch (IOException ex) {
                throw new CompressionException("Unable to decompress payload", ex);
            }
            if (inflated.length > MAX_INFLATED_BYTES) {
                throw new CompressionException("Decompressed payload is too large");
            }
            return inflated;
        }
    }
}
