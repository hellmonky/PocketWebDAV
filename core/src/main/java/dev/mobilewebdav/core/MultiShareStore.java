package dev.mobilewebdav.core;

import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** A virtual root mounts independent stores without exposing provider IDs in URLs. */
public final class MultiShareStore implements ResourceStore {
    public static final class Mount {
        public final String id, name;
        public final ResourceStore store;
        public final boolean writable;
        public Mount(String id, String name, ResourceStore store) {
            this(id, name, store, false);
        }
        public Mount(String id, String name, ResourceStore store, boolean writable) {
            this.id = id; this.name = name; this.store = store;
            this.writable = writable;
        }
    }
    private final Map<String, Mount> mounts = new LinkedHashMap<>();
    private final Node root = new Node("", "共享目录", true, 0, 0, "httpd/unix-directory");

    public MultiShareStore(List<Mount> entries) {
        for (Mount mount : entries) {
            if (!mount.id.matches("[A-Za-z0-9-]+") || mount.name.isEmpty()
                    || mount.name.equals(".") || mount.name.equals("..")
                    || mount.name.matches(".*[/\\\\\\p{Cntrl}].*")
                    || mounts.containsKey(mount.id)
                    || mounts.values().stream().anyMatch(m -> m.name.equals(mount.name))) {
                throw new IllegalArgumentException("Invalid or duplicate mount");
            }
            mounts.put(mount.id, mount);
        }
    }

    @Override public Node root() { return root; }
    private Node wrap(Mount mount, Node node, boolean top) {
        return new Node(mount.id + ":" + node.id, top ? mount.name : node.name,
                node.directory, node.size, node.modified, node.mime);
    }
    private Mount mount(Node node) throws IOException {
        int separator = node.id.indexOf(':');
        Mount mount = separator < 0 ? null : mounts.get(node.id.substring(0, separator));
        if (mount == null) throw new IOException("Unknown share");
        return mount;
    }
    private Node unwrap(Node node) {
        return new Node(node.id.substring(node.id.indexOf(':') + 1), node.name,
                node.directory, node.size, node.modified, node.mime);
    }
    @Override public Node child(Node parent, String name) throws IOException {
        if (parent.id.isEmpty()) {
            for (Mount mount : mounts.values()) {
                if (mount.name.equals(name)) return wrap(mount, mount.store.root(), true);
            }
            return null;
        }
        Mount mount = mount(parent);
        Node node = mount.store.child(unwrap(parent), name);
        return node == null ? null : wrap(mount, node, false);
    }
    @Override public List<Node> children(Node parent) throws IOException {
        List<Node> result = new ArrayList<>();
        if (parent.id.isEmpty()) {
            for (Mount mount : mounts.values()) result.add(wrap(mount, mount.store.root(), true));
        } else {
            Mount mount = mount(parent);
            for (Node node : mount.store.children(unwrap(parent))) result.add(wrap(mount, node, false));
        }
        return result;
    }
    @Override public ReadHandle open(Node file) throws IOException {
        return mount(file).store.open(unwrap(file));
    }
    @Override public boolean writable(Node node) {
        if (node.id.isEmpty()) return false;
        try { return mount(node).writable; }
        catch (IOException e) { return false; }
    }
    private Mount writableMount(Node node) throws IOException {
        Mount entry = mount(node);
        if (!entry.writable) throw new SecurityException("Read-only share");
        return entry;
    }
    private void protectRoot(Mount entry, Node node) throws IOException {
        if (unwrap(node).id.equals(entry.store.root().id)) throw new SecurityException("Cannot modify a share root");
    }
    @Override public Node create(Node parent, String name, String mime) throws IOException {
        Mount entry = writableMount(parent);
        return wrap(entry, entry.store.create(unwrap(parent), name, mime), false);
    }
    @Override public OutputStream write(Node file) throws IOException {
        Mount entry = writableMount(file);
        protectRoot(entry, file);
        return entry.store.write(unwrap(file));
    }
    @Override public void delete(Node node) throws IOException {
        Mount entry = writableMount(node);
        protectRoot(entry, node);
        entry.store.delete(unwrap(node));
    }
    @Override public Node rename(Node node, Node parent, String name) throws IOException {
        Mount entry = writableMount(node);
        protectRoot(entry, node);
        if (entry != writableMount(parent)) return null;
        Node renamed = entry.store.rename(unwrap(node), unwrap(parent), name);
        return renamed == null ? null : wrap(entry, renamed, false);
    }
}
