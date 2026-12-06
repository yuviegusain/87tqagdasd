package com.example.serverpanel;

import org.bukkit.Bukkit;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Creates zip backups of the server (optionally uploading them to Google Drive). */
public class BackupManager {

    public record Item(String name, long size, long mtime, boolean onDrive) { }

    private static final Pattern ZIP = Pattern.compile("^[A-Za-z0-9._\\- ]{1,100}\\.zip$");
    private static final Pattern OURS = Pattern.compile("^backup-\\d{8}-\\d{6}\\.zip$");
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private final PanelPlugin plugin;
    private final GoogleDrive drive;
    private final ExecutorService exec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "ApnaHost-Backup");
        t.setDaemon(true);
        return t;
    });
    private final File metaFile;
    private final Properties meta = new Properties();

    private volatile String state = "idle";     // idle | running | done | error
    private volatile String message = "";

    public BackupManager(PanelPlugin plugin, GoogleDrive drive) {
        this.plugin = plugin;
        this.drive = drive;
        this.metaFile = new File(plugin.getDataFolder(), "backups-meta.properties");
        if (metaFile.exists()) {
            try (FileInputStream in = new FileInputStream(metaFile)) { meta.load(in); } catch (IOException ignored) { }
        }
    }

    public void shutdown() { exec.shutdownNow(); }

    public String state() { return state; }
    public String message() { return message; }

    public String folder() {
        String f = plugin.getConfig().getString("backup.folder", "backups");
        return f.matches("^[A-Za-z0-9_\\-]{1,40}$") ? f : "backups";
    }

    private long maxBytes() { return plugin.getConfig().getLong("backup.max-size-mb", 20480) * 1024 * 1024; }

    private synchronized void saveMeta() {
        try (FileOutputStream out = new FileOutputStream(metaFile)) { meta.store(out, "backup name -> Google Drive file id"); }
        catch (IOException ignored) { }
    }

    private synchronized boolean onDrive(String name) { return meta.containsKey(name); }

    // ------------------------------------------------------------------ control

    public synchronized void start(boolean toDrive, String who) {
        if (state.equals("running")) throw new IllegalArgumentException("A backup is already running");
        if (toDrive && !drive.isLinked()) throw new IllegalArgumentException("Google Drive isn't linked yet");
        state = "running";
        message = "Starting...";
        plugin.getLogger().info("Backup started by " + who + (toDrive ? " (with Google Drive upload)" : ""));
        exec.submit(() -> runBackup(toDrive));
    }

    public synchronized void startUpload(String name, String who) {
        if (!ZIP.matcher(name).matches()) throw new IllegalArgumentException("Bad backup name");
        if (state.equals("running")) throw new IllegalArgumentException("A backup task is already running");
        if (!drive.isLinked()) throw new IllegalArgumentException("Google Drive isn't linked yet");
        state = "running";
        message = "Uploading " + name + " to Google Drive...";
        plugin.getLogger().info("Drive upload of " + name + " started by " + who);
        exec.submit(() -> {
            try {
                uploadToDrive(plugin.files(), name);
                state = "done";
                message = name + " uploaded to Google Drive";
            } catch (Throwable t) {
                fail(t);
            }
        });
    }

    private void fail(Throwable t) {
        state = "error";
        message = t.getMessage() != null ? t.getMessage() : t.toString();
        plugin.getLogger().warning("Backup task failed: " + message);
    }

    private void sync(Runnable r) throws Exception {
        Bukkit.getScheduler().callSyncMethod(plugin, () -> { r.run(); return null; }).get(10, TimeUnit.MINUTES);
    }

    private void cmd(String c) { Bukkit.dispatchCommand(Bukkit.getConsoleSender(), c); }

    private void runBackup(boolean toDrive) {
        boolean saveOff = false;
        try {
            FileOps f = plugin.files();
            message = "Saving worlds...";
            sync(() -> { cmd("save-all flush"); cmd("save-off"); });
            saveOff = true;
            String folder = folder();
            f.mkdir(folder);
            String name = "backup-" + TS.format(LocalDateTime.now()) + ".zip";
            message = "Creating archive...";
            String res = f.archive(includes(f, folder), folder, name, maxBytes());
            sync(() -> cmd("save-on"));
            saveOff = false;
            plugin.getLogger().info("Backup: " + res);
            trimLocal(f, folder);
            if (toDrive) uploadToDrive(f, name);
            state = "done";
            message = res + (toDrive ? " - uploaded to Google Drive" : "");
        } catch (Throwable t) {
            fail(t);
        } finally {
            if (saveOff) {
                try { sync(() -> cmd("save-on")); } catch (Throwable ignored) { }
            }
        }
    }

    private List<String> includes(FileOps f, String folder) throws IOException {
        Set<String> ex = new HashSet<>();
        for (String s : plugin.getConfig().getStringList("backup.exclude")) ex.add(s.toLowerCase(Locale.ROOT));
        ex.add(folder.toLowerCase(Locale.ROOT));
        List<String> out = new ArrayList<>();
        for (FileOps.Entry e : f.list("").entries())
            if (!ex.contains(e.name().toLowerCase(Locale.ROOT))) out.add(e.name());
        if (out.isEmpty()) throw new IllegalArgumentException("Nothing to back up");
        return out;
    }

    private void trimLocal(FileOps f, String folder) {
        int keep = plugin.getConfig().getInt("backup.keep-local", 5);
        if (keep <= 0) return;
        try {
            List<String> names = new ArrayList<>();
            for (Item i : list()) if (OURS.matcher(i.name()).matches()) names.add(i.name());
            names.sort(Comparator.reverseOrder());
            for (int i = keep; i < names.size(); i++) {
                f.delete(folder + "/" + names.get(i));
                synchronized (this) { meta.remove(names.get(i)); }
            }
            saveMeta();
        } catch (Exception e) {
            plugin.getLogger().warning("Backup cleanup skipped: " + e.getMessage());
        }
    }

    private void uploadToDrive(FileOps f, String name) throws IOException, InterruptedException {
        message = "Uploading to Google Drive...";
        Path p = f.resolve(folder() + "/" + name);
        if (!Files.isRegularFile(p)) throw new IllegalArgumentException("Backup file not found: " + name);
        String id = drive.upload(p, name);
        synchronized (this) { meta.setProperty(name, id); }
        saveMeta();
        int keep = plugin.getConfig().getInt("google-drive.keep-remote", 10);
        if (keep > 0) drive.trim(keep);
    }

    // ------------------------------------------------------------------ listing

    public List<Item> list() throws IOException {
        FileOps f = plugin.files();
        Path dir = f.resolve(folder());
        List<Item> out = new ArrayList<>();
        if (!Files.isDirectory(dir)) return out;
        try (Stream<Path> s = Files.list(dir)) {
            s.filter(p -> ZIP.matcher(p.getFileName().toString()).matches()).forEach(p -> {
                try {
                    BasicFileAttributes a = Files.readAttributes(p, BasicFileAttributes.class);
                    if (a.isRegularFile())
                        out.add(new Item(p.getFileName().toString(), a.size(), a.lastModifiedTime().toMillis(), onDrive(p.getFileName().toString())));
                } catch (IOException ignored) { }
            });
        }
        out.sort((a, b) -> Long.compare(b.mtime(), a.mtime()));
        return out;
    }

    public void delete(String name) throws IOException {
        if (!ZIP.matcher(name).matches()) throw new IllegalArgumentException("Bad backup name");
        plugin.files().delete(folder() + "/" + name);
        synchronized (this) { meta.remove(name); }
        saveMeta();
    }

    public String downloadPath(String name) {
        if (!ZIP.matcher(name).matches()) throw new IllegalArgumentException("Bad backup name");
        return folder() + "/" + name;
    }
}
