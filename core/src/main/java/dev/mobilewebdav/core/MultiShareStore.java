package dev.mobilewebdav.core;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** A virtual root mounts independent stores without exposing provider IDs in URLs. */
public final class MultiShareStore implements ResourceStore {
    public static final class Mount {
        public final String id, name;
        public final ResourceStore store;
        public Mount(String id, String name, ResourceStore store) {
            this.id = id; this.name = name; this.store = store;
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
}
