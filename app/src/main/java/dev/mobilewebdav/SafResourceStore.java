package dev.mobilewebdav;

import android.content.ContentResolver;
import android.content.UriPermission;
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
import java.io.OutputStream;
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
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            DocumentsContract.Document.COLUMN_FLAGS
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
    static boolean hasWritePermission(ContentResolver resolver, Uri tree) {
        for (UriPermission grant : resolver.getPersistedUriPermissions())
            if (grant.getUri().equals(tree) && grant.isReadPermission() && grant.isWritePermission()) return true;
        return false;
    }

    @Override public Node root() throws IOException {
        try (Cursor c = resolver.query(document(rootId), PROJECTION, null, null)) {
            if (c == null || !c.moveToFirst()) throw new IOException("Folder is no longer available");
            Node root = node(c);
            if (!root.directory) throw new IOException("Selected document is not a folder");
            return root;
        }
    }

    @Override public Node child(Node parent, String name) throws IOException {
        Uri uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent.id);
        try (Cursor c = resolver.query(uri, PROJECTION, null, null)) {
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
        try (Cursor c = resolver.query(uri, PROJECTION, null, null)) {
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
    private void requireFlag(Node node, int flag) throws IOException {
        try (Cursor cursor = resolver.query(document(node.id), PROJECTION, null, null)) {
            if (cursor == null || !cursor.moveToFirst()) throw new IOException("Document unavailable");
            if ((number(cursor, DocumentsContract.Document.COLUMN_FLAGS, 0) & flag) == 0)
                throw new SecurityException("Document provider does not support this operation");
        }
    }
    @Override public Node create(Node parent, String name, String mime) throws IOException {
        if ("httpd/unix-directory".equals(mime)) mime = DocumentsContract.Document.MIME_TYPE_DIR;
        requireFlag(parent, DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE);
        Uri created = DocumentsContract.createDocument(resolver, document(parent.id), mime, name);
        if (created == null) throw new IOException("Cannot create document");
        String id = DocumentsContract.getDocumentId(created);
        try (Cursor cursor = resolver.query(document(id), PROJECTION, null, null)) {
            if (cursor == null || !cursor.moveToFirst()) throw new IOException("Created document unavailable");
            Node result = node(cursor);
            if (!result.name.equals(name)) {
                DocumentsContract.deleteDocument(resolver, document(id));
                throw new IOException("Provider changed the requested name");
            }
            return result;
        }
    }
    @Override public OutputStream write(Node file) throws IOException {
        requireFlag(file, DocumentsContract.Document.FLAG_SUPPORTS_WRITE);
        OutputStream output = resolver.openOutputStream(document(file.id), "wt");
        if (output == null) throw new IOException("Cannot write document");
        return output;
    }
    @Override public void delete(Node node) throws IOException {
        if (node.id.equals(rootId)) throw new SecurityException("Cannot delete the authorized root");
        requireFlag(node, DocumentsContract.Document.FLAG_SUPPORTS_DELETE);
        if (!DocumentsContract.deleteDocument(resolver, document(node.id))) throw new IOException("Cannot delete document");
    }
    @Override public Node rename(Node node, Node parent, String name) throws IOException {
        if (node.id.equals(rootId)) throw new SecurityException("Cannot rename the authorized root");
        try (Cursor cursor = resolver.query(document(node.id), PROJECTION, null, null)) {
            if (cursor == null || !cursor.moveToFirst()) throw new IOException("Document unavailable");
            if ((number(cursor, DocumentsContract.Document.COLUMN_FLAGS, 0)
                    & DocumentsContract.Document.FLAG_SUPPORTS_RENAME) == 0) return null;
        }
        Uri renamed = DocumentsContract.renameDocument(resolver, document(node.id), name);
        if (renamed == null) throw new IOException("Cannot rename document");
        try (Cursor cursor = resolver.query(renamed, PROJECTION, null, null)) {
            if (cursor == null || !cursor.moveToFirst()) throw new IOException("Renamed document unavailable");
            return node(cursor);
        }
    }
}
