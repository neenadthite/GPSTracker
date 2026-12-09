package com.example.gpstracker;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Uploads positions to Firebase Realtime Database over plain HTTPS — no Firebase SDK,
 * so the app stays dependency-free and works on Android 5.1.
 * Uses anonymous Authentication: sign in once, then refresh the token as needed.
 */
final class FirebaseUploader {
    private final Context context;
    private String idToken;
    private long tokenExpiresAt;

    FirebaseUploader(Context context) {
        this.context = context.getApplicationContext();
    }

    boolean enabled() {
        SharedPreferences prefs = Store.prefs(context);
        return prefs.getBoolean("firebaseEnabled", false)
                && !prefs.getString("firebaseDbUrl", "").trim().isEmpty()
                && !prefs.getString("firebaseKey", "").trim().isEmpty();
    }

    void uploadPosition(String json) {
        write("PUT", "/latest.json", json, "position");
    }

    void uploadEvent(String json) {
        write("POST", "/events.json", json, "event");
    }

    String deviceId() {
        String uid = Store.prefs(context).getString("firebaseUid", "");
        return uid.isEmpty() ? "pending" : uid;
    }

    // --- auth --------------------------------------------------------------

    private String token() throws Exception {
        SharedPreferences prefs = Store.prefs(context);
        if (idToken != null && System.currentTimeMillis() < tokenExpiresAt - 60_000) return idToken;
        String apiKey = prefs.getString("firebaseKey", "").trim();
        String refresh = prefs.getString("firebaseRefresh", "");
        if (!refresh.isEmpty()) {
            try {
                refreshToken(refresh, apiKey);
                return idToken;
            } catch (Exception exception) {
                Store.log(context, "Firebase token refresh failed, signing in again");
            }
        }
        signInAnonymously(apiKey);
        return idToken;
    }

    private void signInAnonymously(String apiKey) throws Exception {
        String url = "https://identitytoolkit.googleapis.com/v1/accounts:signUp?key=" + apiKey;
        String response = request("POST", url, "{\"returnSecureToken\":true}", "application/json").body;
        idToken = extractString(response, "idToken");
        String refresh = extractString(response, "refreshToken");
        String localId = extractString(response, "localId");
        tokenExpiresAt = System.currentTimeMillis() + extractLong(response, "expiresIn") * 1000L;
        Store.prefs(context).edit()
                .putString("firebaseRefresh", refresh)
                .putString("firebaseUid", localId)
                .apply();
        Store.log(context, "Firebase signed in anonymously as " + localId);
    }

    private void refreshToken(String refreshToken, String apiKey) throws Exception {
        String url = "https://securetoken.googleapis.com/v1/token?key=" + apiKey;
        String body = "grant_type=refresh_token&refresh_token=" + refreshToken;
        String response = request("POST", url, body, "application/x-www-form-urlencoded").body;
        idToken = extractString(response, "id_token");
        String newRefresh = extractString(response, "refresh_token");
        tokenExpiresAt = System.currentTimeMillis() + extractLong(response, "expires_in") * 1000L;
        Store.prefs(context).edit().putString("firebaseRefresh", newRefresh).apply();
    }

    // --- database ----------------------------------------------------------

    private void write(String method, String suffix, String json, String label) {
        if (!enabled()) return;
        try {
            String auth = token(); // signs in first so deviceId() is real, not "pending"
            String base = Store.prefs(context).getString("firebaseDbUrl", "").trim().replaceAll("/+$", "");
            String path = "/devices/" + deviceId() + suffix;
            Response response = request(method, base + path + "?auth=" + auth, json, "application/json");
            if (response.code >= 200 && response.code < 300) {
                Store.prefs(context).edit().putLong("lastUploadOk", System.currentTimeMillis()).apply();
            } else {
                Store.log(context, "Firebase " + label + " upload HTTP " + response.code + ": " + response.body);
            }
        } catch (Exception exception) {
            Store.log(context, "Firebase " + label + " upload failed: "
                    + exception.getClass().getSimpleName() + " " + exception.getMessage());
        }
    }

    // --- http + json helpers -----------------------------------------------

    private static class Response {
        final int code;
        final String body;
        Response(int code, String body) { this.code = code; this.body = body; }
    }

    private static Response request(String method, String url, String body, String contentType) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setRequestMethod(method);
        connection.setConnectTimeout(10_000);
        connection.setReadTimeout(10_000);
        connection.setDoOutput(true);
        connection.setRequestProperty("Content-Type", contentType);
        OutputStream out = connection.getOutputStream();
        out.write(body.getBytes(StandardCharsets.UTF_8));
        out.close();
        int code = connection.getResponseCode();
        java.io.InputStream stream = code < 400 ? connection.getInputStream() : connection.getErrorStream();
        java.util.Scanner scanner = new java.util.Scanner(stream, "UTF-8").useDelimiter("\\A");
        String text = scanner.hasNext() ? scanner.next() : "";
        connection.disconnect();
        return new Response(code, text);
    }

    private static String extractString(String json, String key) throws Exception {
        int keyPos = json.indexOf("\"" + key + "\"");
        if (keyPos < 0) throw new Exception("Missing " + key + " in response: " + json);
        int colon = json.indexOf(':', keyPos);
        int valueStart = colon + 1;
        while (valueStart < json.length() && Character.isWhitespace(json.charAt(valueStart))) valueStart++;
        if (valueStart >= json.length() || json.charAt(valueStart) != '"') {
            throw new Exception("Bad " + key + " value in response: " + json);
        }
        int end = json.indexOf('"', ++valueStart);
        return json.substring(valueStart, end);
    }

    private static long extractLong(String json, String key) throws Exception {
        // expiresIn comes back as a JSON string like "3600" on both endpoints
        return Long.parseLong(extractString(json, key));
    }
}
