package com.kollectivemobile.euki.fhir;

import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.zip.Deflater;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Builds a compact JWE ({@code alg:"dir"}, {@code enc:"A256GCM"}, {@code zip:"DEF"}) for a SMART
 * Health Link entirely on-device. The plaintext FHIR Bundle never leaves the phone unencrypted and
 * the AES-256 content key is never sent to the host; it rides in the {@code shlink:/} fragment.
 *
 * <p>Ported from the Drip integration's native module to plain Java (no React Native bridge) so the
 * exact same privacy boundary holds for Euki. For a managed (ktc.joshuamandel.com) link, a master
 * secret is generated and HKDF-SHA256 derives an independent {@code auth} token (control plane) and
 * content {@code key} (data plane), so the server's bearer token can never decrypt the ciphertext.
 */
public final class ShlinkCrypto {
    private static final int KEY_BYTES = 32;
    private static final int IV_BYTES = 12;
    private static final int TAG_BYTES = 16;
    private static final int HMAC_SHA256_BYTES = 32;
    private static final byte[] KTC_AUTH_INFO = "ktc-shl/v1/auth".getBytes(StandardCharsets.UTF_8);
    private static final byte[] KTC_KEY_INFO = "ktc-shl/v1/key".getBytes(StandardCharsets.UTF_8);

    private static final SecureRandom RANDOM = new SecureRandom();

    private ShlinkCrypto() {
    }

    /** A freshly minted managed JWE plus the link's content key and control-plane auth token. */
    public static final class Managed {
        public final String jwe;
        public final String key;
        public final String auth;

        Managed(String jwe, String key, String auth) {
            this.jwe = jwe;
            this.key = key;
            this.auth = auth;
        }
    }

    public static Managed createManagedCompactJwe(String plaintext) throws Exception {
        byte[] masterSecret = new byte[KEY_BYTES];
        RANDOM.nextBytes(masterSecret);

        byte[] auth = hkdfSha256(masterSecret, KTC_AUTH_INFO, KEY_BYTES);
        byte[] key = hkdfSha256(masterSecret, KTC_KEY_INFO, KEY_BYTES);

        return new Managed(encryptCompactJwe(plaintext, key), base64Url(key), base64Url(auth));
    }

    private static String encryptCompactJwe(String plaintext, byte[] key) throws Exception {
        byte[] iv = new byte[IV_BYTES];
        RANDOM.nextBytes(iv);

        String protectedHeader = base64Url(
                "{\"alg\":\"dir\",\"enc\":\"A256GCM\",\"zip\":\"DEF\",\"cty\":\"application/fhir+json\"}"
                        .getBytes(StandardCharsets.UTF_8));

        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        GCMParameterSpec spec = new GCMParameterSpec(TAG_BYTES * 8, iv);
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), spec);
        cipher.updateAAD(protectedHeader.getBytes(StandardCharsets.US_ASCII));

        byte[] encrypted = cipher.doFinal(deflateRaw(plaintext.getBytes(StandardCharsets.UTF_8)));
        int cipherTextLength = encrypted.length - TAG_BYTES;
        byte[] cipherText = new byte[cipherTextLength];
        byte[] tag = new byte[TAG_BYTES];
        System.arraycopy(encrypted, 0, cipherText, 0, cipherTextLength);
        System.arraycopy(encrypted, cipherTextLength, tag, 0, TAG_BYTES);

        return protectedHeader + ".." + base64Url(iv) + "." + base64Url(cipherText) + "." + base64Url(tag);
    }

    private static byte[] deflateRaw(byte[] input) {
        Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION, true);
        deflater.setInput(input);
        deflater.finish();

        ByteArrayOutputStream output = new ByteArrayOutputStream(Math.max(64, input.length / 4));
        byte[] buffer = new byte[8192];
        while (!deflater.finished()) {
            int length = deflater.deflate(buffer);
            output.write(buffer, 0, length);
        }
        deflater.end();
        return output.toByteArray();
    }

    private static byte[] hkdfSha256(byte[] inputKeyingMaterial, byte[] info, int length) throws Exception {
        byte[] salt = new byte[HMAC_SHA256_BYTES];
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(salt, "HmacSHA256"));
        byte[] pseudorandomKey = mac.doFinal(inputKeyingMaterial);

        byte[] output = new byte[length];
        byte[] previousBlock = new byte[0];
        int generated = 0;
        int counter = 1;

        while (generated < length) {
            mac.init(new SecretKeySpec(pseudorandomKey, "HmacSHA256"));
            mac.update(previousBlock);
            mac.update(info);
            mac.update((byte) counter);
            previousBlock = mac.doFinal();

            int bytesToCopy = Math.min(previousBlock.length, length - generated);
            System.arraycopy(previousBlock, 0, output, generated, bytesToCopy);
            generated += bytesToCopy;
            counter++;
        }

        return output;
    }

    static String base64Url(byte[] bytes) {
        return Base64.encodeToString(bytes, Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
    }
}
