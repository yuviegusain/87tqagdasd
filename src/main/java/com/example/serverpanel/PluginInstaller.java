package com.example.serverpanel;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

/** Search Modrinth and install plugin jars into the plugins folder (restart to load). */
public class PluginInstaller {

    private static final String UA = "ApnaHostPanel/1.0 (Minecraft server plugin)";
    private static final String LOADERS = "[\"paper\",\"spigot\",\"bukkit\",\"purpur\",\"folia\"]";

    private final PanelPlugin plugin;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15)).followRedirects(HttpClient.Redirect.NORMAL).build();

    public PluginInstaller(PanelPlugin plugin) { this.plugin = plugin; }

    private static String str(JsonObject o, String k) {
        JsonElement e = o.get(k);
        return (e == null || e.isJsonNull()) ? "" : e.getAsString();
    }

    private static String enc(String s) { return URLEncoder.encode(s, StandardCharsets.UTF_8); }

    private JsonElement getJson(String url) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30))
                    .header("User-Agent", UA).GET().build();
            HttpResponse<String> r = http.send(req, BodyHandlers.ofString());
            if (r.statusCode() != 200) throw new IllegalArgumentException("Modrinth returned HTTP " + r.statusCode());
            return JsonParser.parseString(r.body());
        } catch (IOException e) {
            throw new IllegalArgumentException("Network error: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalArgumentException("Interrupted");
        }
    }

    public String installedJson() {
        JsonArray arr = new JsonArray();
        for (Plugin p : Bukkit.getPluginManager().getPlugins()) {
            JsonObject o = new JsonObject();
            o.addProperty("name", p.getName());
            o.addProperty("version", p.getPluginMeta().getVersion());
            o.addProperty("enabled", p.isEnabled());
            arr.add(o);
        }
        JsonObject res = new JsonObject();
        res.add("plugins", arr);
        res.addProperty("mc", Bukkit.getMinecraftVersion());
        return res.toString();
    }

    public String search(String q) {
        if (q == null) q = "";
        q = q.trim();
        if (q.length() > 80) throw new IllegalArgumentException("Search is too long");
        String facets = "[[\"categories:paper\",\"categories:spigot\",\"categories:bukkit\",\"categories:purpur\",\"categories:folia\"]]";
        String url = "https://api.modrinth.com/v2/search?limit=15&facets=" + enc(facets)
                + (q.isEmpty() ? "&index=downloads" : "&query=" + enc(q));
        JsonObject root = getJson(url).getAsJsonObject();
        JsonArray out = new JsonArray();
        JsonElement hits = root.get("hits");
        if (hits != null && hits.isJsonArray()) {
            for (JsonElement e : hits.getAsJsonArray()) {
                JsonObject h = e.getAsJsonObject();
                JsonObject o = new JsonObject();
                o.addProperty("id", str(h, "project_id"));
                o.addProperty("title", str(h, "title"));
                o.addProperty("description", str(h, "description"));
                o.addProperty("author", str(h, "author"));
                o.addProperty("icon", str(h, "icon_url"));
                JsonElement d = h.get("downloads");
                o.addProperty("downloads", d == null || d.isJsonNull() ? 0 : d.getAsLong());
                out.add(o);
            }
        }
        JsonObject res = new JsonObject();
        res.add("results", out);
        return res.toString();
    }

    public String installModrinth(String projectId, boolean anyVersion) {
        if (projectId == null || !projectId.matches("^[A-Za-z0-9_\\-]{1,64}$")) throw new IllegalArgumentException("Bad project id");
        JsonArray versions = getJson("https://api.modrinth.com/v2/project/" + projectId + "/version?loaders=" + enc(LOADERS)).getAsJsonArray();
        if (versions.size() == 0) throw new IllegalArgumentException("This project has no downloadable plugin versions");
        String mc = Bukkit.getMinecraftVersion();
        JsonObject chosen = null;
        for (JsonElement ve : versions) {
            JsonObject v = ve.getAsJsonObject();
            JsonElement gv = v.get("game_versions");
            if (gv != null && gv.isJsonArray()) {
                for (JsonElement g : gv.getAsJsonArray()) if (g.getAsString().equals(mc)) { chosen = v; break; }
            }
            if (chosen != null) break;
        }
        if (chosen == null) {
            if (!anyVersion)
                throw new IllegalArgumentException("No version lists support for Minecraft " + mc + ". Tick \"Install anyway\" to try the newest one.");
            chosen = versions.get(0).getAsJsonObject();
        }
        JsonArray files = chosen.getAsJsonArray("files");
        if (files == null || files.size() == 0) throw new IllegalArgumentException("That version has no files");
        JsonObject file = files.get(0).getAsJsonObject();
        for (JsonElement fe : files) {
            JsonObject f = fe.getAsJsonObject();
            if (f.has("primary") && f.get("primary").getAsBoolean()) { file = f; break; }
        }
        String sha512 = "";
        JsonElement hs = file.get("hashes");
        if (hs != null && hs.isJsonObject()) sha512 = str(hs.getAsJsonObject(), "sha512");
        String name = fetchAndInstall(str(file, "url"), str(file, "filename"), sha512);
        return "Installed " + name + " (" + str(chosen, "version_number") + "). Restart the server to load it.";
    }

    public String installUrl(String url) {
        URI uri;
        try { uri = URI.create(url.trim()); } catch (Exception e) { throw new IllegalArgumentException("Invalid URL"); }
        String path = uri.getPath() == null ? "" : uri.getPath();
        String name = URLDecoder.decode(path.substring(path.lastIndexOf('/') + 1), StandardCharsets.UTF_8);
        String done = fetchAndInstall(uri.toString(), name, "");
        return "Installed " + done + ". Restart the server to load it.";
    }

    private void checkHost(URI uri) {
        if (uri.getHost() == null || !"https".equalsIgnoreCase(uri.getScheme()))
            throw new IllegalArgumentException("Only https downloads are allowed");
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        List<String> allowed = plugin.getConfig().getStringList("plugins.allowed-download-hosts");
        for (String a : allowed) {
            String h = a.toLowerCase(Locale.ROOT);
            if (host.equals(h) || host.endsWith("." + h)) return;
        }
        throw new IllegalArgumentException("Downloads from " + host + " aren't allowed (see plugins.allowed-download-hosts in config.yml)");
    }

    private String fetchAndInstall(String url, String filename, String sha512) {
        URI uri;
        try { uri = URI.create(url); } catch (Exception e) { throw new IllegalArgumentException("Invalid URL"); }
        checkHost(uri);
        if (!filename.matches("^[A-Za-z0-9._\\-+() ]{1,120}\\.jar$")) throw new IllegalArgumentException("Unsafe or missing .jar file name: " + filename);
        if (filename.equalsIgnoreCase(plugin.jarFile().getName())) throw new IllegalArgumentException("That file name is reserved by Apna Host Panel");
        Path tmp = null;
        try {
            tmp = Files.createTempFile("ahp-plugin-", ".jar");
            HttpRequest req = HttpRequest.newBuilder(uri).timeout(Duration.ofMinutes(5)).header("User-Agent", UA).GET().build();
            HttpResponse<Path> r = http.send(req, BodyHandlers.ofFile(tmp, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING));
            if (r.statusCode() != 200) throw new IllegalArgumentException("Download failed: HTTP " + r.statusCode());
            checkHost(r.uri());
            if (!sha512.isBlank()) {
                String got = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-512").digest(Files.readAllBytes(tmp)));
                if (!got.equalsIgnoreCase(sha512)) throw new IllegalArgumentException("Download didn't match the published checksum - aborted");
            }
            try (ZipFile z = new ZipFile(tmp.toFile())) {
                if (z.getEntry("plugin.yml") == null && z.getEntry("paper-plugin.yml") == null)
                    throw new IllegalArgumentException("That file isn't a Minecraft plugin");
            } catch (ZipException e) {
                throw new IllegalArgumentException("That file isn't a valid jar");
            }
            Path pluginsDir = plugin.getDataFolder().getParentFile().toPath().toRealPath();
            String rel = plugin.files().rel(pluginsDir);
            try (InputStream in = Files.newInputStream(tmp)) {
                plugin.files().upload((rel.isEmpty() ? "" : rel + "/") + filename, in, true);
            }
            plugin.getLogger().info("Plugin installed: " + filename);
            return filename;
        } catch (IOException e) {
            throw new IllegalArgumentException("Install failed: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalArgumentException("Interrupted");
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        } finally {
            if (tmp != null) { try { Files.deleteIfExists(tmp); } catch (IOException ignored) { } }
        }
    }
}
