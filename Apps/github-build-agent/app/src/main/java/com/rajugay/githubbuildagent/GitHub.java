package com.rajugay.githubbuildagent;

import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/** Minimal GitHub REST client built only on Android framework + org.json. */
final class GitHub {

    static final String API = "https://api.github.com";
    static final String DEVICE_CODE_URL = "https://github.com/login/device/code";
    static final String TOKEN_URL = "https://github.com/login/oauth/access_token";

    private GitHub() {}

    static final class Resp {
        final int code;
        final String body;

        Resp(int code, String body) {
            this.code = code;
            this.body = body == null ? "" : body;
        }

        boolean ok() {
            return code >= 200 && code < 300;
        }
    }

    /** URL-encodes a repo-relative path segment by segment (for /contents/). */
    static String encPath(String p) {
        StringBuilder sb = new StringBuilder();
        String[] parts = p.split("/", -1);
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) sb.append('/');
            try {
                sb.append(URLEncoder.encode(parts[i], "UTF-8").replace("+", "%20"));
            } catch (Exception e) {
                sb.append(parts[i]);
            }
        }
        return sb.toString();
    }

    /** The Contents API path for a file in a repository. */
    static String contentsApi(String repo, String path) {
        return "/repos/" + repo + "/contents/" + encPath(path);
    }

    static String b64Text(String s) {
        return Base64.encodeToString(s.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
    }

    static Resp get(String path, String token) throws IOException {
        return request("GET", path, token, null);
    }

    static Resp request(String method, String path, String token, String jsonBody) throws IOException {
        return requestUrl(API + path, method, token, jsonBody,
                "application/json", true);
    }

    /** OAuth endpoints live on github.com and want Accept: application/json. */
    static Resp formPost(String url, String formBody) throws IOException {
        return requestUrl(url, "POST", null, formBody,
                "application/x-www-form-urlencoded", false);
    }

    /** Call any absolute HTTPS endpoint (e.g. GitHub Models) with a token. */
    static Resp absolute(String url, String method, String token, String jsonBody)
            throws IOException {
        return requestUrl(url, method, token, jsonBody, "application/json", false);
    }

    /** Call an OpenCode server endpoint protected by HTTP Basic auth. */
    static Resp absoluteBasic(String url, String method, String user, String password,
                              String jsonBody) throws IOException {
        String credentials = user + ":" + password;
        String auth = "Basic " + Base64.encodeToString(
                credentials.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
        return requestUrlAuth(url, method, auth, jsonBody, "application/json", false);
    }

    /**
     * Fetches only the HTTP status for a URL (used for the OpenAPI docs probe)
     * without downloading a potentially huge swagger page.
     */
    static int codeBasic(String urlString, String user, String password) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(urlString).openConnection();
            c.setRequestMethod("GET");
            c.setConnectTimeout(6000);
            c.setReadTimeout(6000);
            c.setUseCaches(false);
            c.setRequestProperty("Accept", "application/json");
            c.setRequestProperty("User-Agent", "compile-apps-build-agent");
            if (password != null && !password.isEmpty()) {
                String credentials = user + ":" + password;
                c.setRequestProperty("Authorization", "Basic " + Base64.encodeToString(
                        credentials.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP));
            }
            return c.getResponseCode();
        } catch (Exception e) {
            return 0;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** Receives partial text while an SSE response is still streaming. */
    interface Delta {
        void onText(String fullSoFar);
    }

    static final class StreamResult {
        final int code;
        final String text;

        StreamResult(int code, String text) {
            this.code = code;
            this.text = text == null ? "" : text;
        }
    }

    /**
     * Sends an OpenAI-compatible chat request with stream=true and forwards the
     * accumulated text to {@code cb}. Returns the HTTP code and full text; when
     * the endpoint ignores streaming, text stays empty and the caller can fall
     * back to a normal request.
     */
    static StreamResult streamPost(String urlString, String bearer, String jsonBody,
                                   Delta cb) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(urlString).openConnection();
        c.setRequestMethod("POST");
        c.setConnectTimeout(20000);
        c.setReadTimeout(180000);
        c.setUseCaches(false);
        c.setDoOutput(true);
        c.setRequestProperty("Accept", "text/event-stream");
        c.setRequestProperty("Content-Type", "application/json");
        c.setRequestProperty("User-Agent", "compile-apps-build-agent");
        if (bearer != null && !bearer.isEmpty()) {
            c.setRequestProperty("Authorization", "Bearer " + bearer);
        }
        OutputStream os = c.getOutputStream();
        os.write(jsonBody.getBytes(StandardCharsets.UTF_8));
        os.flush();
        os.close();

        int code = c.getResponseCode();
        if (code < 200 || code >= 300) {
            String err = readAll(c.getErrorStream());
            c.disconnect();
            return new StreamResult(code, err);
        }

        StringBuilder all = new StringBuilder();
        BufferedReader br = new BufferedReader(
                new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8));
        try {
            String line;
            while ((line = br.readLine()) != null) {
                if (!line.startsWith("data:")) continue;
                String data = line.substring(5).trim();
                if (data.isEmpty() || "[DONE]".equals(data)) continue;
                try {
                    JSONArray choices = new JSONObject(data).optJSONArray("choices");
                    if (choices == null || choices.length() == 0) continue;
                    JSONObject choice = choices.getJSONObject(0);
                    JSONObject delta = choice.optJSONObject("delta");
                    String piece = delta == null ? "" : str(delta, "content");
                    if (piece.isEmpty()) {
                        piece = str(choice.optJSONObject("message"), "content");
                    }
                    if (!piece.isEmpty()) {
                        all.append(piece);
                        if (cb != null) cb.onText(all.toString());
                    }
                } catch (Exception ignored) {
                    // ignore keep-alive or unrelated events
                }
            }
        } finally {
            br.close();
            c.disconnect();
        }
        return new StreamResult(code, all.toString());
    }

    private static Resp requestUrl(String urlString, String method, String token,                                   String body, String contentType, boolean api)
            throws IOException {
        String auth = (token != null && !token.isEmpty()) ? "Bearer " + token : null;
        return requestUrlAuth(urlString, method, auth, body, contentType, api);
    }

    private static Resp requestUrlAuth(String urlString, String method, String authHeader,
                                       String body, String contentType, boolean api)
            throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(urlString).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(20000);
        c.setReadTimeout(120000);
        c.setUseCaches(false);
        if (api) {
            c.setRequestProperty("Accept", "application/vnd.github+json");
            c.setRequestProperty("X-GitHub-Api-Version", "2022-11-28");
        } else {
            c.setRequestProperty("Accept", "application/json");
        }
        c.setRequestProperty("User-Agent", "compile-apps-build-agent");
        if (authHeader != null && !authHeader.isEmpty()) {
            c.setRequestProperty("Authorization", authHeader);
        }
        if (body != null) {
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", contentType);
            OutputStream os = c.getOutputStream();
            os.write(body.getBytes(StandardCharsets.UTF_8));
            os.flush();
            os.close();
        }
        int code = c.getResponseCode();
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        String text = readAll(in);
        c.disconnect();
        return new Resp(code, text);
    }

    /**
     * Downloads a GitHub Actions artifact ZIP to a file. Follows redirects manually so the
     * token is only ever sent to api.github.com.
     */
    static void downloadArtifactZip(String path, String token, File out) throws IOException {
        String url = API + path;
        for (int hop = 0; hop < 6; hop++) {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setRequestMethod("GET");
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(20000);
            c.setReadTimeout(180000);
            c.setUseCaches(false);
            c.setRequestProperty("Accept", "application/vnd.github+json");
            c.setRequestProperty("User-Agent", "compile-apps-build-agent");
            if (url.startsWith(API)) {
                c.setRequestProperty("Authorization", "Bearer " + token);
            }
            int code = c.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = c.getHeaderField("Location");
                c.disconnect();
                if (loc == null || loc.isEmpty()) {
                    throw new IOException("Redirect without Location");
                }
                url = loc;
                continue;
            }
            if (code < 200 || code >= 300) {
                String err = readAll(c.getErrorStream());
                c.disconnect();
                throw new IOException("HTTP " + code + " while downloading: " + err);
            }
            InputStream in = c.getInputStream();
            try (FileOutputStream fos = new FileOutputStream(out)) {
                copy(in, fos);
            } finally {
                c.disconnect();
            }
            return;
        }
        throw new IOException("Too many redirects");
    }

    static String str(JSONObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.isNull(key)) return "";
        try {
            return String.valueOf(obj.get(key));
        } catch (Exception e) {
            return "";
        }
    }

    private static String readAll(InputStream in) throws IOException {
        return new String(readBytes(in), StandardCharsets.UTF_8);
    }

    private static byte[] readBytes(InputStream in) throws IOException {
        if (in == null) return new byte[0];
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        copy(in, out);
        in.close();
        return out.toByteArray();
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[32768];
        int n;
        while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
    }
}
