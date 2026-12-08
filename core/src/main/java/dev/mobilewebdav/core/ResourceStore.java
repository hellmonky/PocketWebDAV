package dev.mobilewebdav.core;

import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;

/** The protocol knows resource metadata, never Android URIs or filesystem paths. */
public interface ResourceStore {
    final class Node {
        public final String id, name, mime;
        public final boolean directory;
        /** -1 means the document provider does not know the size. */
        public final long size, modified;

        public Node(String id, String name, boolean directory, long size, long modified, String mime) {
            this.id = id;
            this.name = name;
            this.directory = directory;
            this.size = size;
            this.modified = modified;
            this.mime = mime == null ? "application/octet-stream" : mime;
        }

        public String etag() {
            // A metadata validator cannot guarantee byte identity: use a weak ETag.
            return "W/\"" + Integer.toHexString(id.hashCode()) + "-" + size + "-" + modified + "\"";
        }
    }

    interface ReadHandle extends Closeable {
        InputStream stream();
        long size();
        boolean seekable();
        void seek(long offset) throws IOException;
    }

    Node root() throws IOException;
    Node child(Node directory, String name) throws IOException;
    List<Node> children(Node directory) throws IOException;
    ReadHandle open(Node file) throws IOException;
    default boolean writable(Node node) { return false; }
    default Node create(Node parent, String name, String mime) throws IOException {
        throw new SecurityException("Read-only share");
    }
    default OutputStream write(Node file) throws IOException {
        throw new SecurityException("Read-only share");
    }
    default void delete(Node node) throws IOException { throw new SecurityException("Read-only share"); }
    /** Return null when a native rename is unavailable; the protocol can copy then delete. */
    default Node rename(Node node, Node parent, String name) throws IOException { return null; }
}
