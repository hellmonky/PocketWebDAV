package dev.mobilewebdav;

import android.content.ContentResolver;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.webkit.MimeTypeMap;
import dev.mobilewebdav.core.ResourceStore;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** All access stays within the directory explicitly granted by the user. */
final class SafResourceStore implements ResourceStore {
    private static final int MAX_CHILDREN = 10000;
    private static final String[] PROJECTION = {
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
    };
    private final ContentResolver resolver;
    private final Uri tree;
    private final String rootId;

    SafResourceStore(ContentResolver resolver, Uri tree) {
        this.resolver = resolver;
        this.tree = tree;
        this.rootId = DocumentsContract.getTreeDocumentId(tree);
    }

    private Uri document(String id) { return DocumentsContract.buildDocumentUriUsingTree(tree, id); }

    @Override public Node root() throws IOException {
        try (Cursor c = resolver.query(document(rootId), PROJECTION, null, null, null)) {
            if (c == null || !c.moveToFirst()) throw new IOException("Folder is no longer available");
            Node root = node(c);
            if (!root.directory) throw new IOException("Selected document is not a folder");
            return root;
        }
    }

    @Override public Node child(Node parent, String name) throws IOException {
        Uri uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent.id);
        try (Cursor c = resolver.query(uri, PROJECTION, null, null, null)) {
            if (c == null) throw new IOException("Cannot query folder");
            while (c.moveToNext()) {
                Node node = node(c);
                if (node.name.equals(name)) return node;
            }
        }
        return null;
    }

    @Override public List<Node> children(Node parent) throws IOException {
        Uri uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent.id);
        List<Node> result = new ArrayList<>();
        try (Cursor c = resolver.query(uri, PROJECTION, null, null, null)) {
            if (c == null) throw new IOException("Cannot query folder");
            while (c.moveToNext()) {
                if (result.size() >= MAX_CHILDREN) throw new IOException("Folder exceeds 10000 entries");
                Node node = node(c);
                // These names cannot be represented as individual URL path components.
                if (!node.name.equals(".") && !node.name.equals("..")
                        && node.name.indexOf('/') < 0 && node.name.indexOf('\\') < 0
                        && node.name.codePoints().noneMatch(ch -> ch < 32 || ch == 127)) result.add(node);
            }
        }
        return result;
    }

    private Node node(Cursor c) throws IOException {
        String id = string(c, PROJECTION[0], null);
        if (id == null) throw new IOException("Provider returned no document ID");
        String name = string(c, PROJECTION[1], "未命名");
        String mime = string(c, PROJECTION[2], "application/octet-stream");
        boolean directory = DocumentsContract.Document.MIME_TYPE_DIR.equals(mime);
        if (!directory && mime.equals("application/octet-stream")) {
            int dot = name.lastIndexOf('.');
            if (dot >= 0) {
                String inferred = MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substring(dot + 1).toLowerCase(Locale.ROOT));
                if (inferred != null) mime = inferred;
            }
        }
        return new Node(id, name, directory, number(c, PROJECTION[3], -1),
                number(c, PROJECTION[4], 0), mime);
    }

    private static String string(Cursor c, String column, String fallback) {
        int i = c.getColumnIndex(column);
        return i < 0 || c.isNull(i) ? fallback : c.getString(i);
    }

    private static long number(Cursor c, String column, long fallback) {
        int i = c.getColumnIndex(column);
        return i < 0 || c.isNull(i) ? fallback : c.getLong(i);
    }

    @Override public ReadHandle open(Node file) throws IOException {
        ParcelFileDescriptor descriptor = resolver.openFileDescriptor(document(file.id), "r");
        if (descriptor == null) throw new IOException("Cannot open document");
        try {
            long statSize = descriptor.getStatSize();
            boolean canSeek;
            try {
                Os.lseek(descriptor.getFileDescriptor(), 0, OsConstants.SEEK_SET);
                canSeek = true;
            } catch (ErrnoException e) { canSeek = false; }
            final boolean seekable = canSeek;
            InputStream input = new ParcelFileDescriptor.AutoCloseInputStream(descriptor);
            return new ReadHandle() {
                @Override public InputStream stream() { return input; }
                @Override public long size() { return statSize; }
                @Override public boolean seekable() { return seekable; }
                @Override public void seek(long offset) throws IOException {
                    try { Os.lseek(descriptor.getFileDescriptor(), offset, OsConstants.SEEK_SET); }
                    catch (ErrnoException e) { throw new IOException("Provider cannot seek", e); }
                }
                @Override public void close() throws IOException { input.close(); }
            };
        } catch (RuntimeException e) {
            descriptor.close();
            throw e;
        }
    }
}
