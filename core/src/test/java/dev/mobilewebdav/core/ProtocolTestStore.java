package dev.mobilewebdav.core;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/** Real sparse files prove offsets beyond 4 GiB without a simulated protocol backend. */
final class ProtocolTestStore implements ResourceStore {
    final File directory;
    final AtomicInteger opens = new AtomicInteger(), closes = new AtomicInteger(), mutations = new AtomicInteger();
    final AtomicInteger lookups = new AtomicInteger();
    ProtocolTestStore(File directory) { this.directory = directory; }
    ResourceStore mounted() {
        return new MultiShareStore(java.util.Collections.singletonList(
                new MultiShareStore.Mount("movies", "Movies", this, true)));
    }
    private Node node(File file) {
        return new Node(file.getAbsolutePath(), file.getName(), file.isDirectory(),
                file.isDirectory() ? 0 : file.length(), file.lastModified(), "application/octet-stream");
    }
    @Override public Node root() { return node(directory); }
    @Override public Node child(Node parent, String name) throws IOException {
        lookups.incrementAndGet();
        File file = new File(parent.id, name);
        if (!file.getCanonicalPath().startsWith(directory.getCanonicalPath() + File.separator)) return null;
        return file.exists() ? node(file) : null;
    }
    @Override public List<Node> children(Node parent) {
        List<Node> result = new ArrayList<>();
        File[] files = new File(parent.id).listFiles();
        if (files != null) for (File file : files) result.add(node(file));
        return result;
    }
    @Override public ReadHandle open(Node node) throws IOException {
        RandomAccessFile file = new RandomAccessFile(node.id, "r"); opens.incrementAndGet();
        return new ReadHandle() {
            final InputStream input = new InputStream() {
                @Override public int read() throws IOException { return file.read(); }
                @Override public int read(byte[] bytes, int offset, int count) throws IOException { return file.read(bytes, offset, count); }
            };
            @Override public InputStream stream() { return input; }
            @Override public long size() { return node.size; }
            @Override public boolean seekable() { return true; }
            @Override public void seek(long offset) throws IOException { file.seek(offset); }
            @Override public void close() throws IOException { file.close(); closes.incrementAndGet(); }
        };
    }
    @Override public boolean writable(Node node) { return true; }
    @Override public Node create(Node parent, String name, String mime) { mutations.incrementAndGet(); throw new AssertionError("Protocol attempted a write"); }
    @Override public OutputStream write(Node node) { mutations.incrementAndGet(); throw new AssertionError("Protocol attempted a write"); }
    @Override public void delete(Node node) { mutations.incrementAndGet(); throw new AssertionError("Protocol attempted a write"); }
    @Override public Node rename(Node node, Node parent, String name) { mutations.incrementAndGet(); throw new AssertionError("Protocol attempted a write"); }
}
