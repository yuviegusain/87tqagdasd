package com.example.serverpanel;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

/**
 * File manager restricted to the server folder.
 * "hidden" paths are invisible and untouchable (secrets); "locked" paths (the plugin itself)
 * are visible but can't be deleted, renamed, moved, overwritten or edited.
 * Errors meant for the user are thrown as IllegalArgumentException.
 */
public class FileOps {

    public record Entry(String name, boolean dir, long size, long mtime, boolean locked) { }
    public record Listing(String path, List<Entry> entries) { }

    public static final String PROTECTED_MSG = "This item is protected by Apna Host Panel and can't be changed from the panel";

    private final Path root;
    private final Set<Path> hidden;
    private final Set<Path> locked;
    private final long maxArchive;
    private final long maxExtract;
    private final long maxUpload;
    private final int maxEntries;
    private final int maxEditBytes;

    public FileOps(Path rootDir, Set<Path> hidden, Set<Path> locked, long maxArchiveMb, long maxExtractMb,
                   long maxUploadMb, int maxEntries, int maxEditKb) throws IOException {
        this.root = rootDir.toRealPath();
        this.hidden = hidden;
        this.locked = locked;
        this.maxArchive = maxArchiveMb * 1024 * 1024;
        this.maxExtract = maxExtractMb * 1024 * 1024;
        this.maxUpload = maxUploadMb * 1024 * 1024;
        this.maxEntries = maxEntries;
        this.maxEditBytes = maxEditKb * 1024;
    }

    public Path root() { return root; }

    private boolean isHidden(Path p) { return hidden.contains(p); }
    private boolean isLocked(Path p) { return locked.contains(p); }

    /** True if p is, or contains, a protected path (so it can't be deleted/moved). */
    private boolean destructiveBlocked(Path p) {
        for (Path h : hidden) if (h.startsWith(p)) return true;
        for (Path l : locked) if (l.startsWith(p)) return true;
        return false;
    }

    public String rel(Path p) { return root.relativize(p).toString().replace('\\', '/'); }

    /** Resolves a user-supplied relative path, refusing anything outside the server folder. */
    public Path resolve(String rel) {
        if (rel == null) rel = "";
        if (rel.indexOf('\0') >= 0) throw new IllegalArgumentException("Invalid path");
        rel = rel.replace('\\', '/').replaceFirst("^/+", "");
        Path p;
        try {
            p = root.resolve(rel).normalize();
        } catch (InvalidPathException e) {
            throw new IllegalArgumentException("Invalid path");
        }
        if (!p.startsWith(root)) throw new IllegalArgumentException("Path is outside the server folder");
        Path chk = p;
        while (chk != null && !Files.exists(chk, LinkOption.NOFOLLOW_LINKS)) chk = chk.getParent();
        try {
            if (chk == null || !chk.toRealPath().startsWith(root))
                throw new IllegalArgumentException("Path is outside the server folder");
        } catch (IOException e) {
            throw new IllegalArgumentException("Invalid path");
        }
        return p;
    }

    // ------------------------------------------------------------------ browse

    public Listing list(String rel) throws IOException {
        Path dir = resolve(rel);
        if (!Files.isDirectory(dir)) throw new IllegalArgumentException("Not a folder");
        List<Entry> out = new ArrayList<>();
        try (Stream<Path> s = Files.list(dir)) {
            s.filter(p -> !isHidden(p)).limit(5000).forEach(p -> {
                try {
                    BasicFileAttributes a = Files.readAttributes(p, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                    out.add(new Entry(p.getFileName().toString(), a.isDirectory(),
                            a.isDirectory() ? 0 : a.size(), a.lastModifiedTime().toMillis(), destructiveBlocked(p)));
                } catch (IOException ignored) { }
            });
        }
        out.sort(Comparator.comparing((Entry e) -> !e.dir()).thenComparing(e -> e.name().toLowerCase(Locale.ROOT)));
        return new Listing(rel(dir), out);
    }

    public Path downloadable(String rel) {
        Path p = resolve(rel);
        if (!Files.isRegularFile(p) || isHidden(p)) throw new IllegalArgumentException("Not a downloadable file");
        return p;
    }

    // -------------------------------------------------------------- text edit

    public String readText(String rel) throws IOException {
        Path p = resolve(rel);
        if (!Files.isRegularFile(p) || isHidden(p)) throw new IllegalArgumentException("Not a readable file");
        if (Files.size(p) > maxEditBytes)
            throw new IllegalArgumentException("File is too large to edit here (limit " + (maxEditBytes / 1024) + " KB)");
        byte[] b = Files.readAllBytes(p);
        for (byte x : b) if (x == 0) throw new IllegalArgumentException("Binary files can't be edited");
        return new String(b, StandardCharsets.UTF_8);
    }

    public void writeText(String rel, String content) throws IOException {
        Path p = resolve(rel);
        if (isHidden(p) || isLocked(p)) throw new IllegalArgumentException(PROTECTED_MSG);
        if (Files.isDirectory(p)) throw new IllegalArgumentException("That's a folder");
        if (!Files.isDirectory(p.getParent())) throw new IllegalArgumentException("Folder doesn't exist");
        byte[] b = content.getBytes(StandardCharsets.UTF_8);
        if (b.length > maxEditBytes) throw new IllegalArgumentException("Content is too large (limit " + (maxEditBytes / 1024) + " KB)");
        Path tmp = p.resolveSibling("." + p.getFileName() + ".edit");
        Files.write(tmp, b);
        Files.move(tmp, p, StandardCopyOption.REPLACE_EXISTING);
    }

    public void mkdir(String rel) throws IOException {
        Path p = resolve(rel);
        if (p.equals(root)) throw new IllegalArgumentException("Invalid folder name");
        if (Files.exists(p) && !Files.isDirectory(p)) throw new IllegalArgumentException("A file with that name already exists");
        Files.createDirectories(p);
    }

    public void createFile(String rel) throws IOException {
        Path p = resolve(rel);
        if (isHidden(p) || isLocked(p)) throw new IllegalArgumentException(PROTECTED_MSG);
        if (Files.exists(p)) throw new IllegalArgumentException("That name already exists");
        if (!Files.isDirectory(p.getParent())) throw new IllegalArgumentException("Folder doesn't exist");
        Files.createFile(p);
    }

    public void move(String fromRel, String toRel) throws IOException {
        Path from = resolve(fromRel);
        Path to = resolve(toRel);
        if (from.equals(root)) throw new IllegalArgumentException("Can't move the server root");
        if (!Files.exists(from, LinkOption.NOFOLLOW_LINKS)) throw new IllegalArgumentException("Not found: " + fromRel);
        if (destructiveBlocked(from) || isHidden(to) || isLocked(to)) throw new IllegalArgumentException(PROTECTED_MSG);
        if (Files.exists(to, LinkOption.NOFOLLOW_LINKS)) throw new IllegalArgumentException("Destination already exists");
        if (to.startsWith(from)) throw new IllegalArgumentException("Can't move a folder into itself");
        Files.createDirectories(to.getParent());
        if (!to.getParent().toRealPath().startsWith(root)) throw new IllegalArgumentException("Path is outside the server folder");
        Files.move(from, to);
    }

    // ----------------------------------------------------------------- upload

    public long upload(String rel, InputStream in, boolean overwrite) throws IOException {
        Path target = resolve(rel);
        if (target.equals(root)) throw new IllegalArgumentException("Invalid file name");
        String fn = target.getFileName().toString();
        if (isHidden(target) || isLocked(target)) throw new IllegalArgumentException(PROTECTED_MSG);
        if (Files.isDirectory(target)) throw new IllegalArgumentException("A folder with that name exists");
        if (Files.exists(target) && !overwrite) throw new IllegalArgumentException("File already exists: " + fn);
        Files.createDirectories(target.getParent());
        if (!target.getParent().toRealPath().startsWith(root)) throw new IllegalArgumentException("Path is outside the server folder");
        Path tmp = target.resolveSibling("." + fn + ".upload");
        long total = 0;
        byte[] buf = new byte[65536];
        try (OutputStream o = Files.newOutputStream(tmp)) {
            int n;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > maxUpload)
                    throw new IllegalArgumentException("File exceeds the upload limit (" + (maxUpload >> 20) + " MB)");
                o.write(buf, 0, n);
            }
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(tmp);
            throw e;
        }
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        return total;
    }

    // ---------------------------------------------------------------- archive

    public String archive(List<String> rels, String destRel, String name) throws IOException {
        return archive(rels, destRel, name, maxArchive);
    }

    public String archive(List<String> rels, String destRel, String name, long limitBytes) throws IOException {
        if (name == null || !name.matches("^[A-Za-z0-9._\\- ]{1,100}\\.zip$"))
            throw new IllegalArgumentException("Archive name must end in .zip (letters, numbers, . _ - and spaces only)");
        if (rels.isEmpty()) throw new IllegalArgumentException("Nothing selected");
        Path destDir = resolve(destRel);
        if (!Files.isDirectory(destDir)) throw new IllegalArgumentException("Destination folder doesn't exist");
        Path out = destDir.resolve(name).normalize();
        if (Files.exists(out)) throw new IllegalArgumentException("A file named " + name + " already exists there");

        List<Path> sources = new ArrayList<>();
        for (String r : rels) {
            Path s = resolve(r);
            if (s.equals(root)) throw new IllegalArgumentException("Select items inside the server folder, not the root itself");
            if (!Files.exists(s, LinkOption.NOFOLLOW_LINKS)) throw new IllegalArgumentException("Not found: " + r);
            sources.add(s);
        }
        long[] total = {0};
        int[] count = {0};
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(out))) {
            for (Path s : sources) addTree(zos, s, s.getParent(), out, total, count, limitBytes);
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(out);
            throw e;
        }
        return "Created " + name + " (" + count[0] + " files, " + formatSize(Files.size(out)) + ")";
    }

    private static String formatSize(long b) {
        if (b < 1024) return b + " B";
        if (b < 1048576) return (b / 1024) + " KB";
        if (b < 1073741824L) return String.format(Locale.ROOT, "%.1f MB", b / 1048576.0);
        return String.format(Locale.ROOT, "%.2f GB", b / 1073741824.0);
    }

    private void addTree(ZipOutputStream zos, Path src, Path base, Path out, long[] total, int[] count, long limit) throws IOException {
        Files.walkFileTree(src, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult preVisitDirectory(Path d, BasicFileAttributes a) throws IOException {
                zos.putNextEntry(new ZipEntry(base.relativize(d).toString().replace('\\', '/') + "/"));
                zos.closeEntry();
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path f, BasicFileAttributes a) throws IOException {
                if (!a.isRegularFile() || f.equals(out) || isHidden(f)) return FileVisitResult.CONTINUE;
                total[0] += a.size();
                if (total[0] > limit)
                    throw new IllegalArgumentException("Archive would exceed the size limit (" + (limit >> 20) + " MB)");
                zos.putNextEntry(new ZipEntry(base.relativize(f).toString().replace('\\', '/')));
                try {
                    Files.copy(f, zos);
                } catch (IOException e) {
                    // file locked/unreadable mid-copy: store what we have (entry stays valid)
                }
                zos.closeEntry();
                count[0]++;
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path f, IOException e) {
                return FileVisitResult.CONTINUE;
            }
        });
    }

    // -------------------------------------------------------------- unarchive

    public String unarchive(String zipRel, String destRel, boolean overwrite) throws IOException {
        Path zip = resolve(zipRel);
        if (!Files.isRegularFile(zip) || !zip.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".zip"))
            throw new IllegalArgumentException("Select a .zip file");
        Path dest = resolve(destRel);
        if (Files.exists(dest) && !Files.isDirectory(dest)) throw new IllegalArgumentException("Destination is not a folder");
        Files.createDirectories(dest);
        if (!dest.toRealPath().startsWith(root)) throw new IllegalArgumentException("Path is outside the server folder");

        long total = 0;
        int files = 0, skipped = 0, entries = 0;
        byte[] buf = new byte[65536];
        try (ZipFile zf = new ZipFile(zip.toFile())) {
            for (Enumeration<? extends ZipEntry> en = zf.entries(); en.hasMoreElements(); ) {
                ZipEntry ze = en.nextElement();
                if (++entries > maxEntries) throw new IllegalArgumentException("Archive has too many entries (limit " + maxEntries + ")");
                Path target = dest.resolve(ze.getName()).normalize();
                if (!target.startsWith(dest)) throw new IllegalArgumentException("Archive contains an unsafe path and was blocked");
                if (ze.isDirectory()) { Files.createDirectories(target); continue; }
                if (isHidden(target) || isLocked(target) || (Files.exists(target) && !overwrite)) { skipped++; continue; }
                Files.createDirectories(target.getParent());
                if (!target.getParent().toRealPath().startsWith(root)) throw new IllegalArgumentException("Unsafe path in archive");
                try (InputStream in = zf.getInputStream(ze); OutputStream o = Files.newOutputStream(target)) {
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        total += n;
                        if (total > maxExtract)
                            throw new IllegalArgumentException("Extraction exceeds the size limit (" + (maxExtract >> 20) + " MB)");
                        o.write(buf, 0, n);
                    }
                } catch (IllegalArgumentException limit) {
                    Files.deleteIfExists(target);
                    throw limit;
                }
                files++;
            }
        }
        return "Extracted " + files + " files into /" + rel(dest) + (skipped > 0 ? " (" + skipped + " skipped)" : "");
    }

    // ----------------------------------------------------------------- delete

    public void delete(String rel) throws IOException {
        Path p = resolve(rel);
        if (p.equals(root)) throw new IllegalArgumentException("Can't delete the server root");
        if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) throw new IllegalArgumentException("Not found: " + rel);
        if (destructiveBlocked(p)) throw new IllegalArgumentException(PROTECTED_MSG);
        Files.walkFileTree(p, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult visitFile(Path f, BasicFileAttributes a) throws IOException {
                Files.delete(f);
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult postVisitDirectory(Path d, IOException e) throws IOException {
                Files.delete(d);
                return FileVisitResult.CONTINUE;
            }
        });
    }
}
