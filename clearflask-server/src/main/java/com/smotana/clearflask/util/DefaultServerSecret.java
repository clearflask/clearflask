// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.util;

import com.google.common.base.Charsets;
import com.google.common.hash.Hashing;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.Module;
import com.google.inject.Singleton;
import com.google.inject.name.Named;
import com.google.protobuf.ByteString;
import com.google.protobuf.InvalidProtocolBufferException;
import com.kik.config.ice.ConfigSystem;
import com.kik.config.ice.annotations.NoDefaultValue;
import com.smotana.clearflask.core.ServiceInjector;
import com.smotana.clearflask.proto.EncryptedData;
import com.smotana.clearflask.web.ApiException;
import lombok.extern.slf4j.Slf4j;

import javax.crypto.BadPaddingException;
import javax.crypto.Cipher;
import javax.crypto.IllegalBlockSizeException;
import javax.crypto.Mac;
import javax.crypto.NoSuchPaddingException;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import javax.ws.rs.core.Response;
import java.security.InvalidAlgorithmParameterException;
import java.security.InvalidKeyException;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;

import static com.google.common.base.Preconditions.checkArgument;

@Slf4j
@Singleton
public final class DefaultServerSecret implements ServerSecret {

    static final String KEY_SPEC = "AES";
    static final String KEY_SIZE = "256";
    static final String ENCRYPTION_ALGORITHM = "AES/GCM/NoPadding";
    static final String INIT_VECTOR_ALGORITHM = "HmacSHA256";
    static final int AUTH_TAG_LENGTH = 16 * Byte.SIZE;

    public interface Config {
        @NoDefaultValue
        String sharedKey();
    }

    @InjectNamed
    private Config config;

    @Inject
    private ServiceInjector.Environment env;

    private final SecureRandom random = new SecureRandom();

    /** Base64 placeholder shipped in config-local.cfg for the {@code cursor}-named secret. */
    private static final String SHARED_KEY_PLACEHOLDER_CURSOR = "jwlfX7yN6SJXzVXjNCqq+A==";

    protected DefaultServerSecret() {
        super();
    }

    @Inject
    private void validateNotPlaceholder() {
        if (env != null && env.isProduction()
                && SHARED_KEY_PLACEHOLDER_CURSOR.equals(config.sharedKey())) {
            throw new IllegalStateException(
                    "Refusing to start in production with default secret: DefaultServerSecret sharedKey "
                            + "is set to the published placeholder from config-local.cfg. Generate a fresh "
                            + "256-bit AES key and override before deploying.");
        }
    }

    @Override
    public EncryptedData encryptBytes(byte[] plainText) {
        checkArgument(plainText != null);
        return encryptBytes(plainText, getRandomInitVector());
    }

    private EncryptedData encryptBytes(byte[] plainText, byte[] initVector) {
        try {
            Cipher encryptCipher = getEncryptionCipher(getSharedKey(), initVector);
            return EncryptedData.newBuilder()
                    .setCipherText(ByteString.copyFrom(encryptCipher.doFinal(plainText)))
                    .setInitVector(ByteString.copyFrom(initVector))
                    .build();
        } catch (IllegalBlockSizeException | BadPaddingException ex) {
            throw new RuntimeException("Failed to encrypt.", ex);
        }
    }

    @Override
    public String encryptString(String plainText) {
        checkArgument(plainText != null);
        return Base64.getEncoder().encodeToString(encryptBytes(plainText.getBytes(Charsets.UTF_8)).toByteArray());
    }

    @Override
    public String encryptStringDeterministic(String plainText) {
        checkArgument(plainText != null);
        byte[] plainTextBytes = plainText.getBytes(Charsets.UTF_8);
        return Base64.getEncoder().encodeToString(encryptBytes(plainTextBytes, getInitVectorFor(plainTextBytes)).toByteArray());
    }

    @Override
    public byte[] decryptBytes(EncryptedData encryptedData) {
        checkArgument(encryptedData != null);
        try {
            Cipher decryptCipher = getDecryptionCipher(getSharedKey(), encryptedData.getInitVector().toByteArray());
            return decryptCipher.doFinal(encryptedData.getCipherText().toByteArray());
        } catch (IllegalBlockSizeException | BadPaddingException ex) {
            throw new RuntimeException(ex);
        }
    }

    @Override
    public String decryptString(String encryptedData) {
        checkArgument(encryptedData != null);
        // Base64 has no spaces; a '+' sent unescaped in a query string arrives as one
        String base64 = encryptedData.replace(' ', '+');
        EncryptedData parsed;
        try {
            parsed = EncryptedData.parseFrom(Base64.getDecoder().decode(base64));
        } catch (IllegalArgumentException | InvalidProtocolBufferException ex) {
            throw new ApiException(Response.Status.BAD_REQUEST, "Invalid cursor", ex);
        }
        try {
            return new String(decryptBytes(parsed), Charsets.UTF_8);
        } catch (RuntimeException ex) {
            // Tampered ciphertext or one encrypted under a different key
            throw new ApiException(Response.Status.BAD_REQUEST, "Invalid cursor", ex);
        }
    }

    @Override
    public String mac(String text) {
        return Hashing.hmacSha256(getSharedKey()).hashString(text, Charsets.UTF_8).toString();
    }

    private byte[] getRandomInitVector() {
        byte[] bytes = new byte[16];
        this.random.nextBytes(bytes);
        return bytes;
    }

    /** An init vector must never repeat for different texts, hence it is derived from the text. */
    private byte[] getInitVectorFor(byte[] plainText) {
        try {
            Mac mac = Mac.getInstance(INIT_VECTOR_ALGORITHM);
            mac.init(new SecretKeySpec(getSharedKey(), INIT_VECTOR_ALGORITHM));
            return Arrays.copyOf(mac.doFinal(plainText), 16);
        } catch (NoSuchAlgorithmException | InvalidKeyException ex) {
            throw new RuntimeException("Unable to derive init vector", ex);
        }
    }

    private Cipher getEncryptionCipher(byte[] key, byte[] initVector) {
        try {
            Cipher encryptCipher = Cipher.getInstance(ENCRYPTION_ALGORITHM);
            SecretKeySpec keySpec = new SecretKeySpec(key, KEY_SPEC);
            encryptCipher.init(Cipher.ENCRYPT_MODE, keySpec, new GCMParameterSpec(AUTH_TAG_LENGTH, initVector));
            return encryptCipher;
        } catch (NoSuchAlgorithmException | NoSuchPaddingException | InvalidKeyException |
                 InvalidAlgorithmParameterException ex) {
            throw new RuntimeException("Unable to create cipher for key", ex);
        }
    }

    private Cipher getDecryptionCipher(byte[] key, byte[] initVector) {
        try {
            Cipher decryptCipher = Cipher.getInstance(ENCRYPTION_ALGORITHM);
            SecretKeySpec keySpec = new SecretKeySpec(key, KEY_SPEC);
            decryptCipher.init(Cipher.DECRYPT_MODE, keySpec, new GCMParameterSpec(AUTH_TAG_LENGTH, initVector));
            return decryptCipher;
        } catch (NoSuchAlgorithmException | NoSuchPaddingException | InvalidKeyException |
                 InvalidAlgorithmParameterException ex) {
            throw new RuntimeException("Unable to create cipher for key", ex);
        }
    }

    private byte[] getSharedKey() {
        return Base64.getDecoder().decode(config.sharedKey());
    }

    public static Module module(Named name) {
        return new AbstractModule() {
            @Override
            protected void configure() {
                install(ConfigSystem.configModule(Config.class, name));
                install(NamedProviderBinding.namedModule(name, DefaultServerSecret.class, ServerSecret.class));
            }
        };
    }
}
