package com.pocketnt.app;

import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;

import java.io.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/** Read only the drive chosen in Android's picker. Never modify the source. */
final class PocketImport {
    static final String AUTHORITY = "com.pocketnt.app.documents";
    private static final String CONFIG = "Windows/System32/config/";
    private static final String JOURNAL = CONFIG + "POCKETNT.JOURNAL";
    private static final String[] REQUIRED = {
        "Windows/System32/ntdll.dll",
        CONFIG + "SYSTEM", CONFIG + "SOFTWARE", CONFIG + "SAM", CONFIG + "SECURITY",
        CONFIG + "DEFAULT", "Users/user/NTUSER.DAT", JOURNAL,
        "Users/user/AppData", "Program Files", "ProgramData"
    };
    private static final String[] COLUMNS = {Document.COLUMN_DOCUMENT_ID, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED};
    interface Progress { boolean update(int line, long at, long total); }

    private record Entry(String id, boolean directory, long size, long modified) {}
    private final ContentResolver resolver;
    private final Uri tree;
    private final File stage;
    private final Progress progress;
    private final byte[] buffer = new byte[256 * 1024];
    private long bytes;
    private int count;

    PocketImport(ContentResolver resolver, Uri tree, File stage, Progress progress) {
        this.resolver = resolver;
        this.tree = tree;
        this.stage = stage;
        this.progress = progress;
    }

    static boolean accepts(Uri tree) {
        return "content".equals(tree.getScheme()) && AUTHORITY.equals(tree.getAuthority())
                && DocumentsContract.isTreeUri(tree) && "/".equals(DocumentsContract.getTreeDocumentId(tree));
    }

    private Uri doc(String id) { return DocumentsContract.buildDocumentUriUsingTree(tree, id); }

    private void check(int line, long at, long total) throws InterruptedException {
        if (!progress.update(line, at, total)) throw new InterruptedException();
    }

    private static Entry entry(Cursor c) throws IOException {
        String id = c.getString(0);
        boolean folder = Document.MIME_TYPE_DIR.equals(c.getString(1));
        if (id == null || (!folder && (c.isNull(2) || c.getLong(2) < 0)))
            throw new IOException("Incomplete drive metadata");
        return new Entry(id, folder, folder ? 0 : c.getLong(2), c.getLong(3));
    }

    private Cursor query(Uri uri) throws IOException {
        Cursor c = resolver.query(uri, COLUMNS, null, null, null);
        if (c == null) throw new IOException("PocketNT drive unavailable");
        if (c.getExtras().getBoolean(DocumentsContract.EXTRA_LOADING)
                || c.getExtras().containsKey(DocumentsContract.EXTRA_ERROR)) {
            c.close();
            throw new IOException("Incomplete PocketNT directory listing");
        }
        return c;
    }

    // The provider exposes document IDs relative to C:. Check known profile paths
    // explicitly because Windows marks some of them hidden in directory listings.
    private Map<String, Entry> scan(int line, long total) throws IOException, InterruptedException {
        Map<String, Entry> files = new LinkedHashMap<>();
        ArrayDeque<String> pending = new ArrayDeque<>();
        pending.add("/");
        for (String id : REQUIRED) {
            try (Cursor c = query(doc(id))) {
                if (!c.moveToFirst()) throw new IOException("Missing " + id);
                Entry e = entry(c);
                if (!e.id.equals(id) || (e.directory != (id.equals("Program Files")
                        || id.equals("ProgramData") || id.equals("Users/user/AppData")))
                        || (!e.directory && e.size == 0 && !id.equals(JOURNAL)))
                    throw new IOException("Invalid " + id);
                files.put(id, e);
                if (e.directory) pending.add(id);
            }
        }
        while (!pending.isEmpty()) {
            String parent = pending.remove();
            String prefix = parent.equals("/") ? "" : parent + "/";
            check(line, line == 1 ? Math.min(files.size(), total - 1) : bytes, total);
            try (Cursor c = query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent))) {
                while (c.moveToNext()) {
                    Entry e = entry(c);
                    String name = e.id.substring(e.id.lastIndexOf('/') + 1);
                    if (name.isEmpty() || name.equals(".") || name.equals("..") || !e.id.equals(prefix + name)
                            || name.indexOf(0) >= 0) throw new IOException("Invalid drive path");
                    Entry previous = files.putIfAbsent(e.id, e);
                    if (previous != null && !previous.equals(e)) throw changed();
                    if (previous == null && e.directory) pending.add(e.id);
                }
            }
        }
        return files;
    }

    private static IOException changed() {
        return new IOException("Drive changed. Shut down Windows in PocketNT and retry.");
    }

    private InputStream open(String id) throws IOException {
        InputStream input = resolver.openInputStream(doc(id));
        if (input == null) throw new IOException("Cannot read " + id);
        return input;
    }

    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }

    private byte[] digest(InputStream input) throws IOException, InterruptedException {
        MessageDigest hash = sha256();
        try (InputStream stream = input) {
            for (int n; (n = stream.read(buffer)) != -1;) {
                hash.update(buffer, 0, n);
                check(2, bytes, size + 1);
            }
        }
        return hash.digest();
    }

    private long size;

    int copy() throws IOException, InterruptedException {
        if (!stage.isDirectory() || java.nio.file.Files.isSymbolicLink(stage.toPath())
                || !Arrays.equals(stage.list(), new String[0])) throw new IOException("Expected empty staging directory");
        Map<String, Entry> files = scan(1, 100000);
        android.util.Log.i(Kernel.TAG, "PocketNT import: checked " + files.size() + " entries");
        if (files.keySet().stream().noneMatch(id -> id.equalsIgnoreCase("Windows/System32/kernel32.dll")))
            throw new IOException("Missing Windows/System32/kernel32.dll");
        for (Entry e : files.values()) size = Math.addExact(size, e.size);
        if (size > stage.getUsableSpace() - 512L * 1024 * 1024) throw new IOException("Not enough storage for a separate Windows copy");
        check(1, 1, 1);
        byte[] journal = digest(open(JOURNAL));
        for (Entry e : files.values()) {
            check(2, bytes, size + 1);
            File dest = new File(stage, e.id);
            File folder = e.directory ? dest : dest.getParentFile();
            if (!folder.isDirectory() && !folder.mkdirs()) throw new IOException("Cannot create " + folder.getName());
            if (e.directory) continue;
            MessageDigest hash = sha256();
            long copied = 0;
            try (InputStream in = open(e.id); OutputStream out = new FileOutputStream(dest)) {
                for (int n; (n = in.read(buffer)) != -1;) {
                    if ((copied += n) > e.size) throw changed();
                    out.write(buffer, 0, n);
                    hash.update(buffer, 0, n);
                    bytes += n;
                    check(2, bytes, size + 1);
                }
            }
            if (copied != e.size || !Arrays.equals(hash.digest(), digest(new FileInputStream(dest))))
                throw new IOException("Copy verification failed for " + e.id);
            if (e.modified > 0) dest.setLastModified(e.modified);
            count++;
        }
        if (!files.equals(scan(2, size + 1)) || !Arrays.equals(journal, digest(open(JOURNAL)))
                || !Arrays.equals(journal, digest(new FileInputStream(new File(stage, JOURNAL))))) throw changed();
        check(2, size + 1, size + 1);
        android.util.Log.i(Kernel.TAG, "PocketNT import: verified " + count + " files, " + bytes + " bytes");
        return count;
    }
}
