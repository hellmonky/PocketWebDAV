package dev.mobilewebdav.core;

import java.io.Closeable;
import java.io.IOException;
import java.util.List;

/** Protocol adapters only receive these read operations, even on a writable DAV mount. */
final class ReadOnlyFiles {
    static final int MAX_READ = 128 * 1024;
    final ResourceStore store;
    ReadOnlyFiles(ResourceStore store) { this.store = store; }

    static void name(String name) throws IOException {
        if (name.isEmpty() || name.equals(".") || name.equals("..") || name.length() > 255
                || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0
                || name.codePoints().anyMatch(c -> c < 32 || c == 127))
            throw new IOException("Invalid file name");
    }
    ResourceStore.Node lookup(ResourceStore.Node parent, String name, boolean insensitive) throws IOException {
        name(name);
        if (!parent.directory) throw new IOException("Not a directory");
        ResourceStore.Node exact = store.child(parent, name);
        if (exact != null || !insensitive) return exact;
        ResourceStore.Node match = null;
        for (ResourceStore.Node node : list(parent)) {
            if (node.name.equalsIgnoreCase(name)) {
                if (match != null) throw new IOException("Ambiguous file name");
                match = node;
            }
        }
        return match;
    }
    List<ResourceStore.Node> list(ResourceStore.Node directory) throws IOException {
        if (!directory.directory) throw new IOException("Not a directory");
        List<ResourceStore.Node> nodes = store.children(directory);
        if (nodes.size() > 10000) throw new IOException("Directory is too large");
        return nodes;
    }
    ResourceStore.Node path(ResourceStore.Node root, String path, boolean insensitive) throws IOException {
        ResourceStore.Node node = root;
        if (path.isEmpty()) return node;
        for (String part : path.split("/", -1)) {
            node = lookup(node, part, insensitive);
            if (node == null) return null;
        }
        return node;
    }
    OpenFile open(ResourceStore.Node node) throws IOException {
        if (node.directory) throw new IOException("Not a file");
        ResourceStore.ReadHandle handle = store.open(node);
        try {
            long size = handle.size() >= 0 ? handle.size() : node.size;
            if (!handle.seekable() || size < 0) throw new IOException("Source needs a known size and random access");
            return new OpenFile(handle, size);
        } catch (IOException | RuntimeException e) {
            handle.close();
            throw e;
        }
    }
    long size(ResourceStore.Node node) throws IOException {
        if (node.directory) return 0;
        if (node.size >= 0) return node.size;
        try (OpenFile file = open(node)) { return file.size; }
    }
    static final class OpenFile implements Closeable {
        final ResourceStore.ReadHandle handle;
        final long size;
        OpenFile(ResourceStore.ReadHandle handle, long size) { this.handle = handle; this.size = size; }
        synchronized byte[] read(long offset, int count) throws IOException {
            if (offset < 0 || count < 0 || count > MAX_READ) throw new IOException("Invalid read range");
            if (offset >= size || count == 0) return new byte[0];
            int length = (int) Math.min(count, size - offset);
            byte[] bytes = new byte[length];
            handle.seek(offset);
            int done = 0;
            while (done < length) {
                int n = handle.stream().read(bytes, done, length - done);
                if (n < 0) break;
                if (n == 0) throw new IOException("Source made no progress");
                done += n;
            }
            return done == length ? bytes : java.util.Arrays.copyOf(bytes, done);
        }
        @Override public void close() throws IOException { handle.close(); }
    }
}
