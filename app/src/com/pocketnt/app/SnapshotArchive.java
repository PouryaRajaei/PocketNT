package com.pocketnt.app;

import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/** A streaming, ZIP64-capable copy of C:. No host paths, live processes or shared drives. */
final class SnapshotArchive {
    static final String EXTENSION = ".pntsnapshot";
    static final String MIME = "application/octet-stream";
    private static final String HEADER = "pocketnt-snapshot.properties", END = "pocketnt-snapshot.sha256";
    private static final String ROOT = "rootfs/";
    private static final int EXTRA = 0x6e70, LIMIT = 1_000_000;
    private static final long RESERVE = 256L << 20;
    private static final String[] ATTRS = {"user.nt.attributes", "user.nt.security"};
    private static final LinkOption[] NOFOLLOW = {LinkOption.NOFOLLOW_LINKS};
    interface Progress { boolean update(long bytes, long total, String path); }
    record Info(String version, String language, long bytes, int entries) {}
    private record Item(String name, int kind, long size, long modified, int mode, byte[][] attrs, String link) {}

    private static MessageDigest hash() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }

    private static void check(Progress progress, long at, long total, String name) throws InterruptedException {
        if (Thread.currentThread().isInterrupted() || !progress.update(at, total, name)) throw new InterruptedException();
    }

    private static IOException invalid(String detail) { return new IOException("Invalid Windows snapshot: " + detail); }

    private static byte[] attribute(File file, String name) throws IOException {
        try { return Os.getxattr(file.getPath(), name); }
        catch (ErrnoException e) {
            if (e.errno == OsConstants.ENODATA || e.errno == OsConstants.ENOTSUP) return new byte[0];
            throw new IOException("Cannot read " + name + ": " + file, e);
        }
    }

    private static Item item(File root, File file, String name) throws IOException {
        try {
            StructStat s = Os.lstat(file.getPath());
            int kind = OsConstants.S_ISLNK(s.st_mode) ? 2 : OsConstants.S_ISDIR(s.st_mode) ? 1 : 0;
            if (kind == 0 && !OsConstants.S_ISREG(s.st_mode)) throw new IOException("Unsupported file: " + name);
            String link = kind == 2 ? Os.readlink(file.getPath()) : "";
            if (kind == 2) link = portableLink(root, file, link);
            byte[][] attrs = new byte[ATTRS.length][];
            for (int i = 0; i < attrs.length; ++i) attrs[i] = kind == 2 ? new byte[0] : attribute(file, ATTRS[i]);
            if (kind != 2 && attribute(file, "user.nt.disc").length > 0)
                throw new IOException("Copy disc-backed files into C: before exporting: " + name);
            return new Item(name, kind, kind == 1 ? 0 : kind == 2 ? link.getBytes(StandardCharsets.UTF_8).length : s.st_size,
                    s.st_mtim.tv_sec * 1000 + s.st_mtim.tv_nsec / 1_000_000, s.st_mode & 0777, attrs, link);
        } catch (ErrnoException e) { throw new IOException("Cannot read " + name, e); }
    }

    // Convert host-specific absolute targets to drive-local relative links without following them.
    private static String portableLink(File root, File file, String text) throws IOException {
        if (text.isEmpty() || text.indexOf(0) >= 0 || text.getBytes(StandardCharsets.UTF_8).length > 4096)
            throw invalid("link target");

        Path base = root.toPath().toAbsolutePath().normalize();
        Path parent = file.toPath().toAbsolutePath().normalize().getParent();
        Path target = parent.resolve(text).normalize();
        if (!target.startsWith(base)) throw new IOException("Link points outside C: " + file.getName());
        if (!text.startsWith("/")) return text;
        String relative = parent.relativize(target).toString();
        return "./" + (relative.isEmpty() ? "." : relative) + (text.endsWith("/") ? "/" : "");
    }

    private static List<Item> scan(File root, Progress progress) throws IOException, InterruptedException {
        List<Item> all = new ArrayList<>();
        ArrayDeque<File> pending = new ArrayDeque<>();
        pending.push(root);
        while (!pending.isEmpty()) {
            File f = pending.pop();
            String name = root.equals(f) ? ROOT : ROOT + root.toPath().relativize(f.toPath()).toString();
            name = name.replace(File.separatorChar, '/');
            Item entry = item(root, f, name);
            if (entry.kind == 1 && !name.endsWith("/")) entry = new Item(name + "/", entry.kind, entry.size,
                    entry.modified, entry.mode, entry.attrs, entry.link);
            path(entry.name);
            all.add(entry);
            if (all.size() > LIMIT) throw invalid("too many files");
            check(progress, 0, 0, entry.name);
            if (entry.kind == 1) {
                File[] children = f.listFiles();
                if (children == null) throw new IOException("Cannot list " + entry.name);
                Arrays.sort(children, Comparator.comparing(File::getName).reversed());
                for (File child : children) pending.push(child);
            }
        }
        return all;
    }

    private static byte[] metadata(Item item) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeByte(1);
            out.writeByte(item.kind);
            out.writeLong(item.size);
            out.writeLong(item.modified);
            out.writeInt(item.mode);
            for (byte[] attr : item.attrs) {
                if (attr.length > 3000) throw invalid("file attribute too large");
                out.writeShort(attr.length);
                out.write(attr);
            }
        }
        return bytes.toByteArray();
    }

    private static byte[] extra(byte[] data) {
        byte[] all = new byte[data.length + 4];
        all[0] = (byte)EXTRA; all[1] = (byte)(EXTRA >> 8);
        all[2] = (byte)data.length; all[3] = (byte)(data.length >> 8);
        System.arraycopy(data, 0, all, 4, data.length);
        return all;
    }

    private static byte[] metadata(ZipEntry entry) throws IOException {
        byte[] all = entry.getExtra(), found = null;
        if (all == null) throw invalid("missing file metadata");
        for (int at = 0; at < all.length;) {
            if (all.length - at < 4) throw invalid("file metadata");
            int id = (all[at] & 255) | ((all[at + 1] & 255) << 8);
            int size = (all[at + 2] & 255) | ((all[at + 3] & 255) << 8);
            at += 4;
            if (size > all.length - at) throw invalid("file metadata length");
            if (id == EXTRA) {
                if (found != null || size > 6030) throw invalid("duplicate file metadata");
                found = Arrays.copyOfRange(all, at, at + size);
            }
            at += size;
        }
        if (found == null) throw invalid("missing file metadata");
        return found;
    }

    private static Item decode(ZipEntry entry, byte[] metadata) throws IOException {
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(metadata))) {
            if (in.readUnsignedByte() != 1) throw invalid("file metadata version");
            int kind = in.readUnsignedByte();
            long size = in.readLong(), modified = in.readLong();
            int mode = in.readInt();
            if (kind > 2 || size < 0 || (kind == 1 && size != 0) || (kind == 2 && size > 4096)
                    || mode < 0 || mode > 0777 || entry.isDirectory() != (kind == 1)) throw invalid("file metadata values");
            byte[][] attrs = new byte[ATTRS.length][];
            for (int i = 0; i < attrs.length; ++i) {
                int n = in.readUnsignedShort();
                if (n > 3000 || (kind == 2 && n != 0)) throw invalid("file attributes");
                attrs[i] = new byte[n];
                in.readFully(attrs[i]);
            }
            if (in.read() != -1) throw invalid("extra metadata");
            return new Item(entry.getName(), kind, size, modified, mode, attrs, "");
        }
    }

    private static String path(String name) throws IOException {
        if (!name.startsWith(ROOT) || name.length() > 4096 || name.indexOf('\\') >= 0 || name.indexOf(':') >= 0
                || name.indexOf(0) >= 0) throw invalid("file path");
        String relative = name.substring(ROOT.length());
        if (relative.endsWith("/")) relative = relative.substring(0, relative.length() - 1);
        if (relative.isEmpty()) {
            if (!name.equals(ROOT)) throw invalid("root path");
            return "";
        }
        String[] parts = relative.split("/", -1);
        if (parts.length > 256) throw invalid("path depth");
        for (String part : parts) if (part.isEmpty() || part.equals(".") || part.equals("..")) throw invalid("file path");
        return relative;
    }

    private static void mark(MessageDigest digest, String name, byte[] metadata) {
        byte[] path = name.getBytes(StandardCharsets.UTF_8);
        // Lengths separate adjacent records unambiguously, including empty files.
        for (int n : new int[]{path.length, metadata.length})
            for (int shift = 24; shift >= 0; shift -= 8) digest.update((byte)(n >> shift));
        digest.update(path);
        digest.update(metadata);
    }

    static void write(File root, OutputStream output, String version, String language, Progress progress)
            throws IOException, InterruptedException {
        validate(root);
        List<Item> entries = scan(root, progress);
        long total = 0;
        for (Item item : entries) total = Math.addExact(total, item.size);
        Properties props = new Properties();
        props.setProperty("format", "1");
        props.setProperty("architecture", "arm64");
        props.setProperty("created", java.time.Instant.now().toString());
        props.setProperty("windows.version", version);
        props.setProperty("windows.language", language);
        props.setProperty("bytes", Long.toString(total));
        props.setProperty("entries", Integer.toString(entries.size()));
        ByteArrayOutputStream header = new ByteArrayOutputStream();
        props.store(header, "PocketNT Windows snapshot");
        byte[] first = header.toByteArray(), buffer = new byte[256 * 1024];
        MessageDigest digest = hash();
        digest.update(first);
        long done = 0;
        try (ZipOutputStream zip = new ZipOutputStream(new BufferedOutputStream(output))) {
            zip.setLevel(1);
            zip.putNextEntry(new ZipEntry(HEADER));
            zip.write(first);
            zip.closeEntry();
            for (Item item : entries) {
                check(progress, done, total, item.name);
                byte[] meta = metadata(item);
                ZipEntry entry = new ZipEntry(item.name);
                entry.setExtra(extra(meta));
                entry.setTime(item.modified);
                zip.putNextEntry(entry);
                mark(digest, item.name, meta);
                File file = new File(root, path(item.name));
                long copied = 0;
                if (item.kind == 2) {
                    byte[] target = item.link.getBytes(StandardCharsets.UTF_8);
                    zip.write(target); digest.update(target); copied = target.length; done += copied;
                } else if (item.kind == 0) {
                    try (InputStream input = new FileInputStream(file)) {
                        for (int n; (n = input.read(buffer)) != -1;) {
                            copied += n;
                            if (copied > item.size) throw new IOException("C: changed during export");
                            zip.write(buffer, 0, n); digest.update(buffer, 0, n); done += n;
                            check(progress, done, total, item.name);
                        }
                    }
                }
                Item now = item(root, file, item.name);
                if (copied != item.size || !item.link.equals(now.link) || !Arrays.equals(meta, metadata(now)))
                    throw new IOException("C: changed during export: " + item.name);
                zip.closeEntry();
            }
            long expected = total;
            List<Item> after = scan(root, (at, of, name) -> progress.update(expected, expected, name));
            if (after.size() != entries.size()) throw new IOException("C: changed during export");
            for (int i = 0; i < entries.size(); ++i)
                if (!entries.get(i).name.equals(after.get(i).name) || !entries.get(i).link.equals(after.get(i).link)
                        || !Arrays.equals(metadata(entries.get(i)), metadata(after.get(i))))
                    throw new IOException("C: changed during export");
            check(progress, done, total, "");
            zip.putNextEntry(new ZipEntry(END));
            zip.write(hex(digest.digest()));
            zip.closeEntry();
        }
    }

    private static byte[] hex(byte[] bytes) {
        StringBuilder text = new StringBuilder();
        for (byte b : bytes) text.append(String.format(Locale.ROOT, "%02x", b & 255));
        return text.toString().getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] small(InputStream input, int limit) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] buffer = new byte[1024];
        for (int n; (n = input.read(buffer)) != -1;) {
            if (bytes.size() + n > limit) throw invalid("metadata too large");
            bytes.write(buffer, 0, n);
        }
        return bytes.toByteArray();
    }

    static Info read(InputStream input, File stage, Progress progress) throws IOException, InterruptedException {
        if (!Files.isDirectory(stage.toPath(), NOFOLLOW) || !Arrays.equals(stage.list(), new String[0]))
            throw new IOException("Expected empty staging directory");
        Map<String, Item> seen = new LinkedHashMap<>();
        List<Item> links = new ArrayList<>(), directories = new ArrayList<>();
        MessageDigest digest = hash();
        byte[] buffer = new byte[256 * 1024];
        try (ZipInputStream zip = new ZipInputStream(new BufferedInputStream(input))) {
            ZipEntry entry = zip.getNextEntry();
            if (entry == null || !entry.getName().equals(HEADER)) throw invalid("missing header");
            byte[] header = small(zip, 65536);
            digest.update(header);
            Properties props = new Properties();
            props.load(new ByteArrayInputStream(header));
            if (!"1".equals(props.getProperty("format")) || !"arm64".equals(props.getProperty("architecture")))
                throw invalid("unsupported format or architecture");
            long total;
            int count;
            try {
                total = Long.parseLong(props.getProperty("bytes", "-1"));
                count = Integer.parseInt(props.getProperty("entries", "-1"));
            } catch (NumberFormatException e) { throw invalid("archive size"); }
            if (total < 0 || count < 1 || count > LIMIT) throw invalid("archive size");
            if (total > stage.getUsableSpace() - RESERVE) throw new IOException("Not enough storage for a separate Windows copy");
            long done = 0;
            boolean finished = false;
            while ((entry = zip.getNextEntry()) != null) {
                check(progress, done, total, entry.getName());
                if (entry.getName().equals(END)) {
                    if (seen.size() != count || done != total || !MessageDigest.isEqual(small(zip, 64), hex(digest.digest())))
                        throw invalid("checksum or file count");
                    if (zip.getNextEntry() != null) throw invalid("entries after checksum");
                    finished = true;
                    break;
                }
                String relative = path(entry.getName());
                byte[] meta = metadata(entry);
                Item item = decode(entry, meta);
                if (item.size > total - done || seen.size() >= count || seen.putIfAbsent(relative, item) != null)
                    throw invalid("duplicate file or size");
                if (relative.isEmpty()) {
                    if (seen.size() != 1 || item.kind != 1) throw invalid("root directory");
                } else {
                    int slash = relative.lastIndexOf('/');
                    Item parent = seen.get(slash < 0 ? "" : relative.substring(0, slash));
                    if (parent == null || parent.kind != 1) throw invalid("missing directory or link traversal");
                }
                mark(digest, item.name, meta);
                File file = new File(stage, relative);
                if (item.kind == 1) {
                    if (!relative.isEmpty() && !file.mkdir()) throw invalid("directory collision");
                    if (zip.read() != -1) throw invalid("directory contents");
                    directories.add(item);
                } else if (item.kind == 2) {
                    byte[] target = small(zip, 4096);
                    if (target.length != item.size) throw invalid("link size");
                    digest.update(target); done += target.length;
                    String text = new String(target, StandardCharsets.UTF_8);
                    if (!Arrays.equals(target, text.getBytes(StandardCharsets.UTF_8))) throw invalid("link encoding");
                    if (text.startsWith("/")) throw invalid("absolute link");
                    text = portableLink(stage, file, text);
                    links.add(new Item(item.name, item.kind, item.size, item.modified, item.mode, item.attrs, text));
                } else {
                    long copied = 0;
                    try (OutputStream out = Files.newOutputStream(file.toPath(), java.nio.file.StandardOpenOption.CREATE_NEW,
                            java.nio.file.StandardOpenOption.WRITE)) {
                        for (int n; (n = zip.read(buffer)) != -1;) {
                            if (n > item.size - copied) throw invalid("file size");
                            if (stage.getUsableSpace() < n + RESERVE) throw new IOException("Not enough storage");
                            out.write(buffer, 0, n); digest.update(buffer, 0, n); copied += n; done += n;
                            check(progress, done, total, item.name);
                        }
                    }
                    if (copied != item.size) throw invalid("incomplete file");
                    apply(file, item);
                }
            }
            if (!finished) throw invalid("incomplete archive");
            // Validate before creating links. No path used by the installer can be a link.
            validate(stage);
            check(progress, done, total, "");
            try {
                for (Item link : links) {
                    File dest = new File(stage, path(link.name));
                    Path cursor = dest.getParentFile().toPath();
                    for (Path part : java.nio.file.Paths.get(link.link)) {
                        cursor = cursor.resolve(part).normalize();
                        if (!cursor.startsWith(stage.toPath())) throw invalid("link outside C");
                        Item component = seen.get(stage.toPath().relativize(cursor).toString());
                        if (component != null && component.kind == 2) throw invalid("chained link");
                    }
                    Os.symlink(link.link, dest.getPath());
                }
            } catch (ErrnoException e) { throw new IOException("Cannot restore a Windows link", e); }
            Collections.reverse(directories);
            for (Item directory : directories) apply(new File(stage, path(directory.name)), directory);
            return new Info(props.getProperty("windows.version", "Windows snapshot"), props.getProperty("windows.language", ""), total, count);
        }
    }

    private static void apply(File file, Item item) throws IOException {
        try {
            for (int i = 0; i < ATTRS.length; ++i) if (item.attrs[i].length > 0) Os.setxattr(file.getPath(), ATTRS[i], item.attrs[i], 0);
            Os.chmod(file.getPath(), item.mode | (item.kind == 1 ? 0700 : 0600));
            if (!file.setLastModified(item.modified)) throw new IOException("Cannot restore file time: " + file.getName());
        } catch (ErrnoException e) { throw new IOException("Cannot restore file attributes", e); }
    }

    static void validate(File root) throws IOException {
        String config = "Windows/System32/config/";
        for (String name : new String[]{"Windows/System32/ntdll.dll", "Windows/System32/kernel32.dll",
                config + "SYSTEM", config + "SOFTWARE", config + "SAM", config + "SECURITY", config + "DEFAULT",
                config + "POCKETNT.JOURNAL", "Users/user/NTUSER.DAT", "Users/user/AppData", "Program Files", "ProgramData"}) {
            File file = root;
            String[] parts = name.split("/");
            for (int i = 0; i < parts.length; ++i) {
                if (!Files.isDirectory(file.toPath(), NOFOLLOW)) throw invalid("missing directory: " + name);
                File[] children = file.listFiles();
                File next = null;
                if (children != null) for (File child : children) if (child.getName().equalsIgnoreCase(parts[i])) {
                    if (next != null) throw invalid("ambiguous Windows path: " + name);
                    next = child;
                }
                if (next == null) throw invalid("missing " + name);
                file = next;
            }
            boolean directory = name.equals("Users/user/AppData") || name.equals("Program Files") || name.equals("ProgramData");
            if (directory ? !Files.isDirectory(file.toPath(), NOFOLLOW) : !Files.isRegularFile(file.toPath(), NOFOLLOW)
                    || (file.length() == 0 && !name.endsWith("POCKETNT.JOURNAL"))) throw invalid("missing or empty " + name);
        }
    }
}
