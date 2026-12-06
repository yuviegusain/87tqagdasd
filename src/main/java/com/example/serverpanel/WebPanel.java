package com.example.serverpanel;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.bukkit.Bukkit;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;

import java.io.IOException;
import java.io.InputStream;
import java.lang.management.ManagementFactory;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

public class WebPanel {

    private record Session(String user, long exp) { }

    private static final String JSON = "application/json";
    private static final Pattern NAME = Pattern.compile("^[A-Za-z0-9_.]{1,32}$");
    private static final List<String> PERMS = List.of("view", "console", "command", "players", "kick",
            "actions", "files", "backups", "plugins", "users");
    private static final Map<String, String> PERM_FEATURE = Map.of(
            "console", "features.console", "command", "features.send-commands",
            "players", "features.player-list", "kick", "features.kick-ban",
            "actions", "features.server-actions", "files", "features.file-manager",
            "users", "features.user-management", "backups", "features.backups",
            "plugins", "features.plugin-installer");
    private static final Set<String> GET_PATHS = Set.of("/api/me", "/api/status", "/api/console",
            "/api/players", "/api/users", "/api/files/list", "/api/files/download", "/api/files/read",
            "/api/backups", "/api/backups/status", "/api/backups/download", "/api/gdrive/status",
            "/api/plugins/installed", "/api/plugins/search");

    private final PanelPlugin plugin;
    private final PanelPlugin.ConsoleCapture console;
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final Map<String, Deque<Long>> attempts = new ConcurrentHashMap<>();
    private final SecureRandom random = new SecureRandom();
    private HttpServer server;

    public WebPanel(PanelPlugin plugin, PanelPlugin.ConsoleCapture console) {
        this.plugin = plugin;
        this.console = console;
    }

    private FileOps files() { return plugin.files(); }

    public void start() throws IOException {
        String bind = plugin.getConfig().getString("web.bind-address", "0.0.0.0");
        int port = plugin.getConfig().getInt("web.port", 8080);
        server = HttpServer.create(new InetSocketAddress(bind, port), 0);
        server.setExecutor(Executors.newFixedThreadPool(8, r -> {
            Thread t = new Thread(r, "ServerPanel-HTTP");
            t.setDaemon(true);
            return t;
        }));
        server.createContext("/", this::route);
        server.start();
    }

    public void stop() {
        if (server != null) server.stop(0);
    }

    // ---------------------------------------------------------------- routing

    private void route(HttpExchange ex) throws IOException {
        try {
            String path = ex.getRequestURI().getPath();
            String method = ex.getRequestMethod();

            if (path.equals("/") && method.equals("GET")) { page(ex); return; }
            if (path.equals("/api/login") && method.equals("POST")) { login(ex); return; }
            if (!path.startsWith("/api/")) { send(ex, 404, "text/plain", "Not found"); return; }

            Session s = session(ex);
            if (s == null) { err(ex, 401, "Not signed in"); return; }
            String me = s.user();
            if (method.equals("GET") != GET_PATHS.contains(path)) { err(ex, 405, "Method not allowed"); return; }

            switch (path) {
                case "/api/me" -> meInfo(ex, me);
                case "/api/status" -> { if (need(ex, me, "view")) send(ex, 200, JSON, status()); }
                case "/api/console" -> { if (need(ex, me, "console")) consoleLines(ex); }
                case "/api/players" -> { if (need(ex, me, "players")) players(ex); }
                case "/api/command" -> { if (need(ex, me, "command")) command(ex, me); }
                case "/api/kick" -> { if (need(ex, me, "kick")) kickBan(ex, me, false); }
                case "/api/ban" -> { if (need(ex, me, "kick")) kickBan(ex, me, true); }
                case "/api/action" -> { if (need(ex, me, "actions")) action(ex, me); }
                case "/api/logout" -> { sessions.remove(token(ex)); ok(ex, null); }
                case "/api/password" -> changeOwnPassword(ex, me);

                case "/api/users" -> { if (need(ex, me, "users")) listUsers(ex); }
                case "/api/users/add" -> { if (need(ex, me, "users")) addUser(ex, me); }
                case "/api/users/delete" -> { if (need(ex, me, "users")) deleteUser(ex, me); }
                case "/api/users/password" -> { if (need(ex, me, "users")) setUserPassword(ex, me); }
                case "/api/users/role" -> { if (need(ex, me, "users")) setUserRole(ex, me); }

                case "/api/files/list" -> { if (need(ex, me, "files")) fileList(ex); }
                case "/api/files/download" -> { if (need(ex, me, "files")) download(ex, query(ex).getOrDefault("path", "")); }
                case "/api/files/read" -> { if (need(ex, me, "files")) fileRead(ex); }
                case "/api/files/write" -> { if (need(ex, me, "files")) fileWrite(ex, me); }
                case "/api/files/mkdir" -> { if (need(ex, me, "files")) { files().mkdir(form(ex).getOrDefault("path", "")); ok(ex, "Folder created"); } }
                case "/api/files/newfile" -> { if (need(ex, me, "files")) { files().createFile(form(ex).getOrDefault("path", "")); ok(ex, "File created"); } }
                case "/api/files/move" -> { if (need(ex, me, "files")) fileMove(ex, me); }
                case "/api/files/upload" -> { if (need(ex, me, "files")) fileUpload(ex); }
                case "/api/files/archive" -> { if (need(ex, me, "files")) fileArchive(ex, me); }
                case "/api/files/unarchive" -> { if (need(ex, me, "files")) fileUnarchive(ex, me); }
                case "/api/files/delete" -> { if (need(ex, me, "files")) fileDelete(ex, me); }

                case "/api/backups" -> { if (need(ex, me, "backups")) backupList(ex); }
                case "/api/backups/status" -> { if (need(ex, me, "backups")) send(ex, 200, JSON, "{" + bstatus() + "}"); }
                case "/api/backups/create" -> { if (need(ex, me, "backups")) backupCreate(ex, me); }
                case "/api/backups/upload" -> { if (need(ex, me, "backups")) backupUpload(ex, me); }
                case "/api/backups/delete" -> { if (need(ex, me, "backups")) backupDelete(ex, me); }
                case "/api/backups/download" -> { if (need(ex, me, "backups")) download(ex, plugin.backups().downloadPath(query(ex).getOrDefault("name", ""))); }
                case "/api/gdrive/status" -> { if (need(ex, me, "backups")) send(ex, 200, JSON, plugin.drive().statusJson()); }
                case "/api/gdrive/link" -> { if (need(ex, me, "users")) { plugin.drive().startLink(); send(ex, 200, JSON, plugin.drive().statusJson()); } }
                case "/api/gdrive/unlink" -> { if (need(ex, me, "users")) { plugin.drive().unlink(); plugin.getLogger().info("Panel: " + me + " disconnected Google Drive"); ok(ex, "Disconnected"); } }

                case "/api/plugins/installed" -> { if (need(ex, me, "plugins")) send(ex, 200, JSON, plugin.installer().installedJson()); }
                case "/api/plugins/search" -> { if (need(ex, me, "plugins")) send(ex, 200, JSON, plugin.installer().search(query(ex).getOrDefault("q", ""))); }
                case "/api/plugins/install" -> { if (need(ex, me, "plugins")) pluginInstall(ex, me); }
                case "/api/plugins/installurl" -> { if (need(ex, me, "plugins")) pluginInstallUrl(ex, me); }
                default -> err(ex, 404, "Not found");
            }
        } catch (IllegalArgumentException | IllegalStateException e) {
            err(ex, 400, e.getMessage());
        } catch (Exception e) {
            plugin.getLogger().warning("Panel error: " + e);
            err(ex, 500, "Server error");
        }
    }

    // ------------------------------------------------------------------- page

    private void page(HttpExchange ex) throws IOException {
        InputStream in = plugin.getResource("panel.html");
        if (in == null) { send(ex, 500, "text/plain", "panel.html missing"); return; }
        var c = plugin.getConfig();
        String html = new String(in.readAllBytes(), StandardCharsets.UTF_8)
                .replace("{{TITLE}}", escHtml(c.getString("appearance.title", "Apna Host Panel")))
                .replace("{{ACCENT}}", escHtml(c.getString("appearance.accent-color", "")))
                .replace("{{THEME}}", c.getString("appearance.theme", "aurora").toLowerCase().replaceAll("[^a-z]", ""))
                .replace("{{REFRESH}}", String.valueOf(Math.max(500, c.getInt("appearance.refresh-ms", 2000))));
        send(ex, 200, "text/html; charset=utf-8", html);
    }

    // ------------------------------------------------------- auth & permissions

    private void login(HttpExchange ex) throws IOException {
        String ip = ex.getRemoteAddress().getAddress().getHostAddress();
        int max = plugin.getConfig().getInt("auth.max-attempts-per-minute", 5);
        long now = System.currentTimeMillis();
        Deque<Long> q = attempts.computeIfAbsent(ip, k -> new ArrayDeque<>());
        synchronized (q) {
            while (!q.isEmpty() && now - q.peekFirst() > 60_000) q.pollFirst();
            if (q.size() >= max) { err(ex, 429, "Too many attempts, wait a minute"); return; }
        }
        Map<String, String> f = form(ex);
        UserStore.User u = plugin.users().verify(f.getOrDefault("user", ""), f.getOrDefault("pass", ""));
        if (u == null) {
            synchronized (q) { q.addLast(now); }
            err(ex, 401, "Invalid username or password");
            return;
        }
        byte[] b = new byte[32];
        random.nextBytes(b);
        String tok = HexFormat.of().formatHex(b);
        long ttl = plugin.getConfig().getInt("auth.session-minutes", 60) * 60_000L;
        sessions.put(tok, new Session(u.name(), now + ttl));
        plugin.getLogger().info("Panel login: " + u.name() + " from " + ip);
        ex.getResponseHeaders().add("Set-Cookie", "sp_session=" + tok + "; Path=/; HttpOnly; SameSite=Strict");
        ok(ex, null);
    }

    private String token(HttpExchange ex) {
        String h = ex.getRequestHeaders().getFirst("Cookie");
        if (h == null) return "";
        for (String part : h.split(";")) {
            String p = part.trim();
            if (p.startsWith("sp_session=")) return p.substring(11);
        }
        return "";
    }

    private Session session(HttpExchange ex) {
        String t = token(ex);
        Session s = sessions.get(t);
        if (s == null) return null;
        if (s.exp() < System.currentTimeMillis() || plugin.users().get(s.user()) == null) {
            sessions.remove(t);
            return null;
        }
        return s;
    }

    private void killSessions(String user, String keepToken) {
        sessions.entrySet().removeIf(e -> e.getValue().user().equalsIgnoreCase(user) && !e.getKey().equals(keepToken));
    }

    private boolean can(String user, String perm) {
        UserStore.User u = plugin.users().get(user);
        if (u == null) return false;
        List<String> list = plugin.getConfig().getStringList("roles." + u.role());
        if (!(list.contains("*") || list.contains(perm))) return false;
        String feature = PERM_FEATURE.get(perm);
        return feature == null || plugin.getConfig().getBoolean(feature, true);
    }

    private boolean need(HttpExchange ex, String me, String perm) throws IOException {
        if (can(me, perm)) return true;
        err(ex, 403, "You don't have permission for this");
        return false;
    }

    private List<String> roleNames() {
        ConfigurationSection s = plugin.getConfig().getConfigurationSection("roles");
        return s == null ? List.of("admin") : new ArrayList<>(s.getKeys(false));
    }

    private void meInfo(HttpExchange ex, String me) throws IOException {
        UserStore.User u = plugin.users().get(me);
        StringBuilder sb = new StringBuilder("{\"name\":\"" + esc(u.name()) + "\",\"role\":\"" + esc(u.role()) + "\",\"perms\":[");
        boolean first = true;
        for (String p : PERMS) {
            if (!can(me, p)) continue;
            if (!first) sb.append(',');
            first = false;
            sb.append('"').append(p).append('"');
        }
        send(ex, 200, JSON, sb.append("]}").toString());
    }

    private void changeOwnPassword(HttpExchange ex, String me) throws IOException {
        Map<String, String> f = form(ex);
        if (plugin.users().verify(me, f.getOrDefault("old", "")) == null)
            throw new IllegalArgumentException("Current password is incorrect");
        String e = plugin.users().setPassword(me, f.getOrDefault("new", ""));
        if (e != null) throw new IllegalArgumentException(e);
        killSessions(me, token(ex));
        plugin.getLogger().info("Panel: " + me + " changed their password");
        ok(ex, "Password changed");
    }

    // ------------------------------------------------------------ user admin

    private void listUsers(HttpExchange ex) throws IOException {
        StringBuilder sb = new StringBuilder("{\"roles\":[");
        List<String> roles = roleNames();
        for (int i = 0; i < roles.size(); i++) sb.append(i > 0 ? "," : "").append('"').append(esc(roles.get(i))).append('"');
        sb.append("],\"users\":[");
        boolean first = true;
        for (UserStore.User u : plugin.users().list()) {
            if (!first) sb.append(',');
            first = false;
            sb.append("{\"name\":\"").append(esc(u.name())).append("\",\"role\":\"").append(esc(u.role())).append("\"}");
        }
        send(ex, 200, JSON, sb.append("]}").toString());
    }

    private String checkedRole(String role) {
        if (role == null || !roleNames().contains(role)) throw new IllegalArgumentException("Unknown role");
        return role;
    }

    private void addUser(HttpExchange ex, String me) throws IOException {
        Map<String, String> f = form(ex);
        String name = f.getOrDefault("name", "");
        String e = plugin.users().add(name, f.getOrDefault("pass", ""), checkedRole(f.get("role")));
        if (e != null) throw new IllegalArgumentException(e);
        plugin.getLogger().info("Panel: " + me + " created user " + name + " (" + f.get("role") + ")");
        ok(ex, "User created");
    }

    private void deleteUser(HttpExchange ex, String me) throws IOException {
        String name = form(ex).getOrDefault("name", "");
        if (name.equalsIgnoreCase(me)) throw new IllegalArgumentException("You can't delete your own account");
        String e = plugin.users().delete(name);
        if (e != null) throw new IllegalArgumentException(e);
        killSessions(name, "");
        plugin.getLogger().info("Panel: " + me + " deleted user " + name);
        ok(ex, "User deleted");
    }

    private void setUserPassword(HttpExchange ex, String me) throws IOException {
        Map<String, String> f = form(ex);
        String name = f.getOrDefault("name", "");
        String e = plugin.users().setPassword(name, f.getOrDefault("pass", ""));
        if (e != null) throw new IllegalArgumentException(e);
        killSessions(name, name.equalsIgnoreCase(me) ? token(ex) : "");
        plugin.getLogger().info("Panel: " + me + " reset password of " + name);
        ok(ex, "Password updated");
    }

    private void setUserRole(HttpExchange ex, String me) throws IOException {
        Map<String, String> f = form(ex);
        String name = f.getOrDefault("name", "");
        String e = plugin.users().setRole(name, checkedRole(f.get("role")));
        if (e != null) throw new IllegalArgumentException(e);
        plugin.getLogger().info("Panel: " + me + " set role of " + name + " to " + f.get("role"));
        ok(ex, "Role updated");
    }

    // ------------------------------------------------------------- file manager

    private List<String> lines(String s) {
        List<String> out = new ArrayList<>();
        if (s != null) for (String l : s.split("\n")) if (!l.isBlank()) out.add(l.trim());
        return out;
    }

    private void fileList(HttpExchange ex) throws IOException {
        FileOps.Listing l = files().list(query(ex).getOrDefault("path", ""));
        StringBuilder sb = new StringBuilder("{\"path\":\"" + esc(l.path()) + "\",\"entries\":[");
        for (int i = 0; i < l.entries().size(); i++) {
            FileOps.Entry e = l.entries().get(i);
            if (i > 0) sb.append(',');
            sb.append("{\"name\":\"").append(esc(e.name())).append("\",\"dir\":").append(e.dir())
              .append(",\"size\":").append(e.size()).append(",\"mtime\":").append(e.mtime())
              .append(",\"locked\":").append(e.locked()).append('}');
        }
        send(ex, 200, JSON, sb.append("]}").toString());
    }

    private void fileRead(HttpExchange ex) throws IOException {
        String path = query(ex).getOrDefault("path", "");
        String content = files().readText(path);
        send(ex, 200, JSON, "{\"path\":\"" + esc(path) + "\",\"content\":\"" + esc(content) + "\"}");
    }

    private void fileWrite(HttpExchange ex, String me) throws IOException {
        int limit = plugin.getConfig().getInt("files.max-edit-kb", 1024) * 1024 * 3 + 4096;
        Map<String, String> f = form(ex, limit);
        String path = f.getOrDefault("path", "");
        files().writeText(path, f.getOrDefault("content", ""));
        plugin.getLogger().info("Panel: " + me + " edited " + path);
        ok(ex, "Saved");
    }

    private void fileMove(HttpExchange ex, String me) throws IOException {
        Map<String, String> f = form(ex);
        files().move(f.getOrDefault("from", ""), f.getOrDefault("to", ""));
        plugin.getLogger().info("Panel: " + me + " moved " + f.get("from") + " -> " + f.get("to"));
        ok(ex, "Done");
    }

    private void fileUpload(HttpExchange ex) throws IOException {
        Map<String, String> q = query(ex);
        long n = files().upload(q.getOrDefault("path", ""), ex.getRequestBody(), "1".equals(q.get("overwrite")));
        ok(ex, "Uploaded " + n + " bytes");
    }

    private void download(HttpExchange ex, String rel) throws IOException {
        Path p = files().downloadable(rel);
        String fname = p.getFileName().toString().replaceAll("[^A-Za-z0-9._\\- ]", "_");
        var h = ex.getResponseHeaders();
        h.set("Content-Type", "application/octet-stream");
        h.set("Content-Disposition", "attachment; filename=\"" + fname + "\"");
        h.set("X-Content-Type-Options", "nosniff");
        ex.sendResponseHeaders(200, Files.size(p));
        Files.copy(p, ex.getResponseBody());
        ex.close();
    }

    private void fileArchive(HttpExchange ex, String me) throws IOException {
        Map<String, String> f = form(ex);
        String msg = files().archive(lines(f.get("paths")), f.getOrDefault("dest", ""), f.getOrDefault("name", ""));
        plugin.getLogger().info("Panel: " + me + " archived -> " + msg);
        ok(ex, msg);
    }

    private void fileUnarchive(HttpExchange ex, String me) throws IOException {
        Map<String, String> f = form(ex);
        String msg = files().unarchive(f.getOrDefault("zip", ""), f.getOrDefault("dest", ""), "1".equals(f.get("overwrite")));
        plugin.getLogger().info("Panel: " + me + " unarchived " + f.get("zip") + " -> " + msg);
        ok(ex, msg);
    }

    private void fileDelete(HttpExchange ex, String me) throws IOException {
        List<String> paths = lines(form(ex).get("paths"));
        if (paths.isEmpty()) throw new IllegalArgumentException("Nothing selected");
        for (String p : paths) files().delete(p);
        plugin.getLogger().info("Panel: " + me + " deleted " + paths);
        ok(ex, "Deleted " + paths.size() + " item(s)");
    }

    // ---------------------------------------------------------------- backups

    private String bstatus() {
        return "\"state\":\"" + esc(plugin.backups().state()) + "\",\"message\":\"" + esc(plugin.backups().message()) + "\"";
    }

    private void backupList(HttpExchange ex) throws IOException {
        var c = plugin.getConfig();
        StringBuilder sb = new StringBuilder("{" + bstatus() + ",\"folder\":\"" + esc(plugin.backups().folder()) + "\"");
        sb.append(",\"auto\":{\"enabled\":").append(c.getBoolean("backup.auto.enabled", false))
          .append(",\"hours\":").append(c.getLong("backup.auto.interval-hours", 24))
          .append(",\"drive\":").append(c.getBoolean("backup.auto.upload-to-drive", false))
          .append(",\"keep\":").append(c.getInt("backup.keep-local", 5)).append("},\"items\":[");
        List<BackupManager.Item> items = plugin.backups().list();
        for (int i = 0; i < items.size(); i++) {
            BackupManager.Item it = items.get(i);
            if (i > 0) sb.append(',');
            sb.append("{\"name\":\"").append(esc(it.name())).append("\",\"size\":").append(it.size())
              .append(",\"mtime\":").append(it.mtime()).append(",\"drive\":").append(it.onDrive()).append('}');
        }
        send(ex, 200, JSON, sb.append("]}").toString());
    }

    private void backupCreate(HttpExchange ex, String me) throws IOException {
        boolean toDrive = "1".equals(form(ex).get("drive"));
        plugin.backups().start(toDrive, me);
        ok(ex, "Backup started");
    }

    private void backupUpload(HttpExchange ex, String me) throws IOException {
        plugin.backups().startUpload(form(ex).getOrDefault("name", ""), me);
        ok(ex, "Upload started");
    }

    private void backupDelete(HttpExchange ex, String me) throws IOException {
        String name = form(ex).getOrDefault("name", "");
        plugin.backups().delete(name);
        plugin.getLogger().info("Panel: " + me + " deleted backup " + name);
        ok(ex, "Backup deleted");
    }

    // ---------------------------------------------------------------- plugins

    private void pluginInstall(HttpExchange ex, String me) throws IOException {
        Map<String, String> f = form(ex);
        String msg = plugin.installer().installModrinth(f.getOrDefault("id", ""), "1".equals(f.get("any")));
        plugin.getLogger().info("Panel: " + me + " -> " + msg);
        ok(ex, msg);
    }

    private void pluginInstallUrl(HttpExchange ex, String me) throws IOException {
        String msg = plugin.installer().installUrl(form(ex).getOrDefault("url", ""));
        plugin.getLogger().info("Panel: " + me + " -> " + msg);
        ok(ex, msg);
    }

    // --------------------------------------------------------- server controls

    private String status() {
        Runtime rt = Runtime.getRuntime();
        double tps;
        try { tps = Math.min(20.0, Bukkit.getTPS()[0]); } catch (Throwable t) { tps = 20.0; }
        return "{\"name\":\"" + esc(Bukkit.getServer().getName()) + "\","
                + "\"version\":\"" + esc(Bukkit.getMinecraftVersion()) + "\","
                + "\"online\":" + Bukkit.getOnlinePlayers().size() + ","
                + "\"max\":" + Bukkit.getMaxPlayers() + ","
                + "\"tps\":" + String.format(Locale.ROOT, "%.2f", tps) + ","
                + "\"usedMb\":" + ((rt.totalMemory() - rt.freeMemory()) / 1048576) + ","
                + "\"maxMb\":" + (rt.maxMemory() / 1048576) + ","
                + "\"uptime\":" + (ManagementFactory.getRuntimeMXBean().getUptime() / 1000) + "}";
    }

    private void consoleLines(HttpExchange ex) throws IOException {
        long since = 0;
        try { since = Long.parseLong(query(ex).getOrDefault("since", "0")); } catch (NumberFormatException ignored) { }
        long[] next = new long[1];
        List<String> l = console.since(since, next);
        StringBuilder sb = new StringBuilder("{\"next\":" + next[0] + ",\"lines\":[");
        for (int i = 0; i < l.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append('"').append(esc(l.get(i))).append('"');
        }
        send(ex, 200, JSON, sb.append("]}").toString());
    }

    private void players(HttpExchange ex) throws IOException {
        StringBuilder sb = new StringBuilder("{\"players\":[");
        boolean first = true;
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (!first) sb.append(',');
            first = false;
            sb.append("{\"name\":\"").append(esc(p.getName())).append("\",\"world\":\"")
              .append(esc(p.getWorld().getName())).append("\",\"ping\":").append(p.getPing()).append('}');
        }
        send(ex, 200, JSON, sb.append("]}").toString());
    }

    private void command(HttpExchange ex, String me) throws IOException {
        String cmd = form(ex).getOrDefault("cmd", "").trim();
        if (cmd.startsWith("/")) cmd = cmd.substring(1);
        if (cmd.isEmpty() || cmd.length() > 500 || cmd.contains("\n") || cmd.contains("\r"))
            throw new IllegalArgumentException("Bad command");
        String first = cmd.split(" ")[0].toLowerCase(Locale.ROOT);
        int colon = first.lastIndexOf(':');          // minecraft:stop, bukkit:reload ...
        if (colon >= 0) first = first.substring(colon + 1);
        for (String b : plugin.getConfig().getStringList("blocked-commands"))
            if (b.equalsIgnoreCase(first)) throw new IllegalArgumentException("That command is blocked (the panel offers Restart instead of Stop)");
        run(cmd, me);
        ok(ex, null);
    }

    private void kickBan(HttpExchange ex, String me, boolean ban) throws IOException {
        String name = form(ex).getOrDefault("name", "");
        if (!NAME.matcher(name).matches()) throw new IllegalArgumentException("Bad player name");
        run((ban ? "ban " : "kick ") + name, me);
        ok(ex, null);
    }

    private void action(HttpExchange ex, String me) throws IOException {
        String a = form(ex).getOrDefault("a", "");
        switch (a) {
            case "save" -> { run("save-all", me); ok(ex, "World saved"); }
            case "restart" -> {
                int delay = Math.max(0, plugin.getConfig().getInt("restart.delay-seconds", 10));
                String rc = plugin.getConfig().getString("restart.command", "restart");
                console.add("> [" + me + "] restart (in " + delay + "s)");
                plugin.getLogger().info("Panel: " + me + " requested a restart");
                Bukkit.getScheduler().runTask(plugin, () -> {
                    Bukkit.broadcastMessage("§e[Server] §fRestarting in " + delay + " seconds...");
                    Bukkit.getScheduler().runTaskLater(plugin, () -> Bukkit.dispatchCommand(Bukkit.getConsoleSender(), rc), delay * 20L);
                });
                ok(ex, "Restart scheduled in " + delay + " seconds");
            }
            default -> throw new IllegalArgumentException("Unknown action");
        }
    }

    private void run(String cmd, String who) {
        console.add("> [" + who + "] " + cmd);
        Bukkit.getScheduler().runTask(plugin, () -> Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd));
    }

    // ---------------------------------------------------------------- helpers

    private Map<String, String> query(HttpExchange ex) {
        Map<String, String> m = new HashMap<>();
        String q = ex.getRequestURI().getRawQuery();
        if (q == null) return m;
        for (String pair : q.split("&")) {
            int i = pair.indexOf('=');
            if (i > 0) m.put(URLDecoder.decode(pair.substring(0, i), StandardCharsets.UTF_8),
                             URLDecoder.decode(pair.substring(i + 1), StandardCharsets.UTF_8));
        }
        return m;
    }

    private Map<String, String> form(HttpExchange ex) throws IOException { return form(ex, 65536); }

    private Map<String, String> form(HttpExchange ex, int limit) throws IOException {
        byte[] body = ex.getRequestBody().readNBytes(limit + 1);
        if (body.length > limit) throw new IllegalArgumentException("Request is too large");
        Map<String, String> m = new HashMap<>();
        for (String pair : new String(body, StandardCharsets.UTF_8).split("&")) {
            int i = pair.indexOf('=');
            if (i > 0) m.put(URLDecoder.decode(pair.substring(0, i), StandardCharsets.UTF_8),
                             URLDecoder.decode(pair.substring(i + 1), StandardCharsets.UTF_8));
        }
        return m;
    }

    private void ok(HttpExchange ex, String msg) throws IOException {
        send(ex, 200, JSON, msg == null ? "{\"ok\":true}" : "{\"ok\":true,\"msg\":\"" + esc(msg) + "\"}");
    }

    private void err(HttpExchange ex, int code, String msg) throws IOException {
        send(ex, code, JSON, "{\"error\":\"" + esc(msg == null ? "Error" : msg) + "\"}");
    }

    private void send(HttpExchange ex, int code, String type, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        var h = ex.getResponseHeaders();
        h.set("Content-Type", type);
        h.set("Cache-Control", "no-store");
        h.set("X-Content-Type-Options", "nosniff");
        h.set("X-Frame-Options", "DENY");
        ex.sendResponseHeaders(code, b.length);
        ex.getResponseBody().write(b);
        ex.close();
    }

    private static String esc(String s) {
        StringBuilder sb = new StringBuilder();
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> { if (c < 0x20) sb.append(String.format("\\u%04x", (int) c)); else sb.append(c); }
            }
        }
        return sb.toString();
    }

    private static String escHtml(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }
}
