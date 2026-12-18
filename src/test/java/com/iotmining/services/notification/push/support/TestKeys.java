package com.iotmining.services.notification.push.support;

import com.iotmining.services.notification.push.application.PushJson;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;

/** Provider credentials made for this test run. They give access to nothing. */
public final class TestKeys {

    /** Signs APNs provider tokens. */
    public static final KeyPair APNS = keyPair("EC", 256);

    private TestKeys() {
    }

    public static KeyPair keyPair(String algorithm, int size) {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance(algorithm);
            generator.initialize(size);
            return generator.generateKeyPair();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A key file as Apple hands it out, in base64. */
    public static String p8(KeyPair keys) {
        return base64(pem(keys));
    }

    /** A service account file whose tokens come from {@code tokenUri}, in base64. */
    public static String serviceAccount(String tokenUri) {
        return base64(new String(PushJson.bytes(PushJson.object()
                .put("type", "service_account")
                .put("project_id", "test-project")
                .put("private_key_id", "test-key")
                .put("private_key", pem(keyPair("RSA", 2048)))
                .put("client_email", "push@test-project.example.com")
                .put("client_id", "1")
                .put("token_uri", tokenUri)), StandardCharsets.UTF_8));
    }

    private static String pem(KeyPair keys) {
        return "-----BEGIN PRIVATE KEY-----\n" // gitleaks:allow
                + Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(keys.getPrivate().getEncoded())
                + "\n-----END PRIVATE KEY-----\n";
    }

    private static String base64(String text) {
        return Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }
}
