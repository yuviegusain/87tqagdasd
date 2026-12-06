package com.example.serverpanel;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Google Drive backup upload using the OAuth "device" flow (no redirect URL needed).
 * Scope is drive.file, so the panel can only see files it created itself.
 * The refresh token is kept in plugins/ApnaHostPanel/gdrive.yml (hidden from the file manager).
 */
public class GoogleDrive {

    private static final String SCOPE = "https://www.googleapis.com/auth/drive.file";
    private static final String TOKEN_URL = "https://oauth2.googleapis.com/token";

    private final PanelPlugin plugin;
    private final File file;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(20)).followRedirects(HttpClient.Redirect.NORMAL).build();

    private volatile String refreshToken;
    private volatile String folderId;
    private volatile String accessToken;
    private volatile long accessExp;

    private volatile String linkState = "idle";   // idle | pending | error
    private volatile String userCode = "";
    private volatile String verifyUrl = "";
    private volatile String linkError = "";
    private volatile long linkGen = 0;

    public GoogleDrive(PanelPlugin plugin) {
        this.plugin = plugin;
        this.file = new File(plugin.getDataFolder(), "gdrive.yml");
        load();
    }

    public final void load() {
        YamlConfiguration y = YamlConfiguration.loadConfiguration(file);
        String rt = y.getString("refresh-token", "");
        refreshToken = rt.isBlank() ? null : rt;
        String fid = y.getString("folder-id", "");
        folderId = fid.isBlank() ? null : fid;
        accessToken = null;
    }

    private void save() {
        YamlConfiguration y = new YamlConfiguration();
        y.set("refresh-token", refreshToken == null ? "" : refreshToken);
        y.set("folder-id", folderId == null ? "" : folderId);
        try {
            file.getParentFile().mkdirs();
            y.save(file);
        } catch (IOException e) {
            plugin.getLogger().warning("Could not save gdrive.yml: " + e.getMessage());
        }
    }

    private String clientId() { return plugin.getConfig().getString("google-drive.client-id", "").trim(); }
    private String clientSecret() { return plugin.getConfig().getString("google-drive.client-secret", "").trim(); }

    public boolean configured() { return !clientId().isEmpty() && !clientSecret().isEmpty(); }
    public boolean isLinked() { return refreshToken != null && !refreshToken.isBlank(); }

    // ------------------------------------------------------------ JSON helpers

    private static JsonObject obj(String body) {
        try {
            JsonElement e = JsonParser.parseString(body);
            return e.isJsonObject() ? e.getAsJsonObject() : new JsonObject();
        } catch (Exception ex) {
            return new JsonObject();
        }
    }

    private static String str(JsonObject o, String k, String def) {
        JsonElement e = o.get(k);
        return (e == null || e.isJsonNull()) ? def : e.getAsString();
    }

    private static long num(JsonObject o, String k, long def) {
        try {
            JsonElement e = o.get(k);
            return (e == null || e.isJsonNull()) ? def : e.getAsLong();
        } catch (Exception ex) {
            return def;
        }
    }

    private static String brief(String s) {
        String t = s == null ? "" : s.replaceAll("\\s+", " ");
        return t.length() > 200 ? t.substring(0, 200) + "..." : t;
    }

    private HttpResponse<String> form(String url, Map<String, String> data) throws IOException, InterruptedException {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : data.entrySet()) {
            if (sb.length() > 0) sb.append('&');
            sb.append(URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8)).append('=')
              .append(URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8));
        }
        HttpRequest req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(BodyPublishers.ofString(sb.toString())).build();
        return http.send(req, BodyHandlers.ofString());
    }

    // ----------------------------------------------------------------- linking

    public void startLink() {
        if (!configured())
            throw new IllegalArgumentException("Put google-drive.client-id and client-secret in config.yml first, then run /panel reload");
        try {
            Map<String, String> d = new LinkedHashMap<>();
            d.put("client_id", clientId());
            d.put("scope", SCOPE);
            HttpResponse<String> r = form("https://oauth2.googleapis.com/device/code", d);
            JsonObject o = obj(r.body());
            if (r.statusCode() != 200)
                throw new IllegalArgumentException("Google refused: " + str(o, "error_description", str(o, "error", "HTTP " + r.statusCode())));
            final long gen = ++linkGen;
            final String deviceCode = str(o, "device_code", "");
            final int interval = (int) Math.max(3, num(o, "interval", 5));
            final long expires = System.currentTimeMillis() + num(o, "expires_in", 1800) * 1000L;
            userCode = str(o, "user_code", "");
            verifyUrl = str(o, "verification_url", "https://www.google.com/device");
            linkState = "pending";
            linkError = "";
            Thread t = new Thread(() -> poll(gen, deviceCode, interval, expires), "ApnaHost-GDriveLink");
            t.setDaemon(true);
            t.start();
        } catch (IOException e) {
            throw new IllegalArgumentException("Could not reach Google: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalArgumentException("Interrupted");
        }
    }

    private void poll(long gen, String deviceCode, int interval, long expires) {
        try {
            while (gen == linkGen && System.currentTimeMillis() < expires) {
                Thread.sleep(interval * 1000L);
                if (gen != linkGen) return;
                Map<String, String> d = new LinkedHashMap<>();
                d.put("client_id", clientId());
                d.put("client_secret", clientSecret());
                d.put("device_code", deviceCode);
                d.put("grant_type", "urn:ietf:params:oauth:grant-type:device_code");
                HttpResponse<String> r = form(TOKEN_URL, d);
                JsonObject o = obj(r.body());
                if (r.statusCode() == 200 && o.has("refresh_token")) {
                    refreshToken = str(o, "refresh_token", "");
                    accessToken = str(o, "access_token", "");
                    accessExp = System.currentTimeMillis() + num(o, "expires_in", 3600) * 1000L - 60_000L;
                    folderId = null;
                    save();
                    linkState = "idle";
                    plugin.getLogger().info("Google Drive linked.");
                    return;
                }
                String e = str(o, "error", "");
                if (e.equals("authorization_pending")) continue;
                if (e.equals("slow_down")) { interval += 5; continue; }
                linkState = "error";
                linkError = e.equals("access_denied") ? "Access was denied in Google" : str(o, "error_description", e);
                return;
            }
            if (gen == linkGen) {
                linkState = "error";
                linkError = "The code expired - click Connect again";
            }
        } catch (Exception e) {
            if (gen == linkGen) {
                linkState = "error";
                linkError = String.valueOf(e.getMessage());
            }
        }
    }

    public void unlink() {
        linkGen++;
        String rt = refreshToken;
        refreshToken = null;
        accessToken = null;
        folderId = null;
        linkState = "idle";
        file.delete();
        if (rt != null) {
            try {   // best effort revoke
                Map<String, String> d = new LinkedHashMap<>();
                d.put("token", rt);
                form("https://oauth2.googleapis.com/revoke", d);
            } catch (Exception ignored) { }
        }
    }

    public String statusJson() {
        JsonObject o = new JsonObject();
        o.addProperty("configured", configured());
        o.addProperty("linked", isLinked());
        o.addProperty("state", linkState);
        o.addProperty("userCode", userCode);
        o.addProperty("url", verifyUrl);
        o.addProperty("error", linkError);
        o.addProperty("folder", plugin.getConfig().getString("google-drive.folder-name", "ApnaHostPanel Backups"));
        return o.toString();
    }

    // ------------------------------------------------------------------ upload

    private synchronized String token() throws IOException, InterruptedException {
        if (!isLinked()) throw new IllegalStateException("Google Drive isn't linked yet");
        if (accessToken != null && System.currentTimeMillis() < accessExp) return accessToken;
        Map<String, String> d = new LinkedHashMap<>();
        d.put("client_id", clientId());
        d.put("client_secret", clientSecret());
        d.put("refresh_token", refreshToken);
        d.put("grant_type", "refresh_token");
        HttpResponse<String> r = form(TOKEN_URL, d);
        JsonObject o = obj(r.body());
        if (r.statusCode() != 200) {
            if (str(o, "error", "").equals("invalid_grant"))
                throw new IllegalStateException("Google Drive access expired or was revoked - reconnect it in the Backups tab");
            throw new IllegalStateException("Google token error: " + str(o, "error_description", str(o, "error", "HTTP " + r.statusCode())));
        }
        accessToken = str(o, "access_token", "");
        accessExp = System.currentTimeMillis() + num(o, "expires_in", 3600) * 1000L - 60_000L;
        return accessToken;
    }

    private synchronized String folder(String tok) throws IOException, InterruptedException {
        if (folderId != null && !folderId.isBlank()) return folderId;
        JsonObject meta = new JsonObject();
        meta.addProperty("name", plugin.getConfig().getString("google-drive.folder-name", "ApnaHostPanel Backups"));
        meta.addProperty("mimeType", "application/vnd.google-apps.folder");
        HttpRequest req = HttpRequest.newBuilder(URI.create("https://www.googleapis.com/drive/v3/files?fields=id"))
                .timeout(Duration.ofSeconds(30)).header("Authorization", "Bearer " + tok)
                .header("Content-Type", "application/json; charset=UTF-8")
                .POST(BodyPublishers.ofString(meta.toString())).build();
        HttpResponse<String> r = http.send(req, BodyHandlers.ofString());
        if (r.statusCode() != 200)
            throw new IOException("Could not create the Drive folder (is the Google Drive API enabled?): HTTP " + r.statusCode() + " " + brief(r.body()));
        folderId = str(obj(r.body()), "id", "");
        save();
        return folderId;
    }

    /** Uploads a file into the backup folder; returns the Drive file id. */
    public String upload(Path path, String name) throws IOException, InterruptedException {
        for (int attempt = 0; attempt < 2; attempt++) {
            String tok = token();
            String folder = folder(tok);
            JsonObject meta = new JsonObject();
            meta.addProperty("name", name);
            JsonArray parents = new JsonArray();
            parents.add(folder);
            meta.add("parents", parents);
            HttpRequest init = HttpRequest.newBuilder(URI.create("https://www.googleapis.com/upload/drive/v3/files?uploadType=resumable&fields=id"))
                    .timeout(Duration.ofSeconds(60)).header("Authorization", "Bearer " + tok)
                    .header("Content-Type", "application/json; charset=UTF-8")
                    .header("X-Upload-Content-Type", "application/zip")
                    .header("X-Upload-Content-Length", String.valueOf(Files.size(path)))
                    .POST(BodyPublishers.ofString(meta.toString())).build();
            HttpResponse<String> r = http.send(init, BodyHandlers.ofString());
            if (r.statusCode() == 404 && attempt == 0) { folderId = null; continue; }   // folder was deleted in Drive
            if (r.statusCode() != 200)
                throw new IOException("Drive upload could not start: HTTP " + r.statusCode() + " " + brief(r.body()));
            String loc = r.headers().firstValue("Location").orElseThrow(() -> new IOException("Drive gave no upload URL"));
            HttpRequest put = HttpRequest.newBuilder(URI.create(loc)).timeout(Duration.ofHours(6))
                    .header("Content-Type", "application/zip")
                    .PUT(BodyPublishers.ofFile(path)).build();
            HttpResponse<String> u = http.send(put, BodyHandlers.ofString());
            if (u.statusCode() != 200 && u.statusCode() != 201)
                throw new IOException("Drive upload failed: HTTP " + u.statusCode() + " " + brief(u.body()));
            return str(obj(u.body()), "id", "");
        }
        throw new IOException("Drive upload failed");
    }

    /** Keeps only the newest 'keep' backups in the Drive folder. */
    public void trim(int keep) {
        try {
            String tok = token();
            String folder = folder(tok);
            String q = "'" + folder + "' in parents and trashed=false";
            URI uri = URI.create("https://www.googleapis.com/drive/v3/files?pageSize=200&orderBy=createdTime%20desc&fields=files(id)&q="
                    + URLEncoder.encode(q, StandardCharsets.UTF_8));
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(30))
                    .header("Authorization", "Bearer " + tok).GET().build(), BodyHandlers.ofString());
            if (r.statusCode() != 200) return;
            JsonElement files = obj(r.body()).get("files");
            if (files == null || !files.isJsonArray()) return;
            JsonArray arr = files.getAsJsonArray();
            for (int i = keep; i < arr.size(); i++) {
                String id = str(arr.get(i).getAsJsonObject(), "id", "");
                if (id.isEmpty()) continue;
                http.send(HttpRequest.newBuilder(URI.create("https://www.googleapis.com/drive/v3/files/" + id))
                        .timeout(Duration.ofSeconds(30)).header("Authorization", "Bearer " + tok).DELETE().build(), BodyHandlers.ofString());
            }
        } catch (Exception e) {
            plugin.getLogger().warning("Drive cleanup skipped: " + e.getMessage());
        }
    }
}
