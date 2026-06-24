package com.kollectivemobile.euki.fhir;

import android.util.Base64;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Mints a managed SMART Health Link backed by the ktc.joshuamandel.com companion server and can
 * later take it down. The plaintext Bundle is encrypted on-device ({@link ShlinkCrypto}); the
 * server only ever receives the compact JWE ciphertext plus opaque metadata. The content key lives
 * only in the returned {@code shlink:/} fragment, so the host is blind to the cycle data.
 *
 * <p>Because the link is managed, the host enforces real auto-expiry and a use-limit, and the
 * caller can revoke it ({@code DELETE /api/manage}) — the controls the sharing UI honestly surfaces.
 */
public final class SmartHealthLink {
    private static final String DEFAULT_SERVER = "https://ktc.joshuamandel.com";
    private static final String DEFAULT_VIEWER = "https://periodicity.fhir.me/";
    private static final long DEFAULT_LIFETIME_SECONDS = 24 * 60 * 60;
    private static final int DEFAULT_MAX_USES = 25;
    private static final int TIMEOUT_MS = 20000;
    private static final String BUNDLE_CONTENT_TYPE = "application/fhir+json";
    private static final String LABEL = "Euki period-tracking FHIR export";

    private SmartHealthLink() {
    }

    /** A live, revocable share. Keep {@link #auth} to take the link down later. */
    public static final class Result {
        public final String viewerUrl;
        public final String shlink;
        public final String dataUrl;
        public final String auth;
        public final long expiresAt;
        public final int maxUses;

        Result(String viewerUrl, String shlink, String dataUrl, String auth, long expiresAt, int maxUses) {
            this.viewerUrl = viewerUrl;
            this.shlink = shlink;
            this.dataUrl = dataUrl;
            this.auth = auth;
            this.expiresAt = expiresAt;
            this.maxUses = maxUses;
        }
    }

    public static Result create(String bundleJson, long nowMillis) throws Exception {
        ShlinkCrypto.Managed managed = ShlinkCrypto.createManagedCompactJwe(bundleJson);
        long exp = (nowMillis / 1000) + DEFAULT_LIFETIME_SECONDS;

        String dataUrl = createKtcLink(managed.auth, exp, DEFAULT_MAX_USES);
        uploadKtcJwe(managed.jwe, managed.auth);

        JsonObject payload = new JsonObject();
        payload.addProperty("url", dataUrl);
        payload.addProperty("key", managed.key);
        payload.addProperty("flag", "U");
        payload.addProperty("label", LABEL);
        payload.addProperty("exp", exp);
        payload.addProperty("v", 1);

        String shlink = "shlink:/" + base64Url(payload.toString().getBytes(StandardCharsets.UTF_8));
        String viewerUrl = DEFAULT_VIEWER.split("#")[0] + "#" + shlink;
        return new Result(viewerUrl, shlink, dataUrl, managed.auth, exp, DEFAULT_MAX_USES);
    }

    /** Purge the ciphertext and deactivate the link so it stops resolving. */
    public static void revoke(String auth) throws Exception {
        HttpURLConnection connection = open(DEFAULT_SERVER + "/api/manage", "DELETE");
        connection.setRequestProperty("authorization", "Bearer " + auth);
        try {
            readResult(connection, "Could not revoke SHLink");
        } finally {
            connection.disconnect();
        }
    }

    private static String createKtcLink(String auth, long exp, int maxUses) throws Exception {
        HttpURLConnection connection = open(DEFAULT_SERVER + "/api/links", "POST");
        connection.setRequestProperty("authorization", "Bearer " + auth);
        connection.setRequestProperty("content-type", "application/json");
        connection.setDoOutput(true);

        JsonObject body = new JsonObject();
        body.addProperty("flag", "U");
        body.addProperty("exp", exp);
        body.addProperty("maxUses", maxUses);
        writeBody(connection, body.toString().getBytes(StandardCharsets.UTF_8));

        String response = readResult(connection, "Could not create KTC SHLink");
        connection.disconnect();
        JsonObject parsed = JsonParser.parseString(response).getAsJsonObject();
        if (!parsed.has("url")) {
            throw new IOException("KTC SHLink server did not return a data URL");
        }
        return parsed.get("url").getAsString();
    }

    private static void uploadKtcJwe(String jwe, String auth) throws Exception {
        HttpURLConnection connection = open(DEFAULT_SERVER + "/api/manage/files", "POST");
        connection.setRequestProperty("authorization", "Bearer " + auth);
        connection.setRequestProperty("content-type", BUNDLE_CONTENT_TYPE);
        connection.setDoOutput(true);
        writeBody(connection, jwe.getBytes(StandardCharsets.US_ASCII));
        readResult(connection, "Could not upload encrypted SHLink payload");
        connection.disconnect();
    }

    private static HttpURLConnection open(String url, String method) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setRequestMethod(method);
        connection.setConnectTimeout(TIMEOUT_MS);
        connection.setReadTimeout(TIMEOUT_MS);
        return connection;
    }

    private static void writeBody(HttpURLConnection connection, byte[] body) throws IOException {
        try (OutputStream out = connection.getOutputStream()) {
            out.write(body);
        }
    }

    private static String readResult(HttpURLConnection connection, String errorPrefix) throws IOException {
        int status = connection.getResponseCode();
        InputStream stream = status >= 200 && status < 300
                ? connection.getInputStream() : connection.getErrorStream();
        String body = stream == null ? "" : readAll(stream);
        if (status < 200 || status >= 300) {
            throw new IOException(errorPrefix + ": HTTP " + status
                    + (body.isEmpty() ? "" : (": " + body)));
        }
        return body;
    }

    private static String readAll(InputStream stream) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int read;
        while ((read = stream.read(buffer)) != -1) {
            out.write(buffer, 0, read);
        }
        return out.toString("UTF-8");
    }

    private static String base64Url(byte[] bytes) {
        return Base64.encodeToString(bytes, Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
    }
}
