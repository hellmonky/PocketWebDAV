package dev.mobilewebdav.core;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Read-only NFSv3, MOUNTv3 and optional portmapper v2, over TCP only. */
public final class NfsServer extends ReadOnlyTcpServer {
    private static final int NFS = 100003, MOUNT = 100005, PORTMAP = 100000;
    private static final int MAX_RECORD = 256 * 1024;
    private static final String[] METHODS = {"NULL", "GETATTR", "SETATTR", "LOOKUP", "ACCESS", "READLINK",
            "READ", "WRITE", "CREATE", "MKDIR", "SYMLINK", "MKNOD", "REMOVE", "RMDIR", "RENAME", "LINK",
            "READDIR", "READDIRPLUS", "FSSTAT", "FSINFO", "PATHCONF", "COMMIT"};
    private final int requestedMountPort, requestedDiscoveryPort;
    private int mountPort, discoveryPort;
    private final byte[] secret = new byte[32];
    private final Map<String, Entry> handles = new LinkedHashMap<>(128, .75f, true);
    private static final class Entry {
        final ResourceStore.Node node;
        final String path;
        final byte[] handle;
        Entry(ResourceStore.Node node, String path, byte[] handle) {
            this.node = node; this.path = path; this.handle = handle;
        }
    }
    private static final class Failure extends IOException {
        final int status;
        Failure(int status) { this.status = status; }
    }
    public NfsServer(ResourceStore store, int mountPort, Listener listener) {
        this(store, mountPort, 111, listener);
    }
    public NfsServer(ResourceStore store, int mountPort, int discoveryPort, Listener listener) {
        super(store, listener);
        requestedMountPort = mountPort; requestedDiscoveryPort = discoveryPort;
        new SecureRandom().nextBytes(secret);
    }
    @Override public void start(InetAddress address, int port) throws IOException {
        try {
            super.start(address, port);
            mountPort = listen(address, requestedMountPort);
            // Failure of privileged discovery does not prevent explicit-port clients from reading.
            if (requestedDiscoveryPort >= 0) {
                try { discoveryPort = listen(address, requestedDiscoveryPort); }
                catch (IOException ignored) { discoveryPort = 0; }
            }
        } catch (IOException | RuntimeException e) { close(); throw e; }
    }
    public int mountPort() { return mountPort; }
    public int discoveryPort() { return discoveryPort; }
    private byte[] digest(String id) {
        try {
            MessageDigest hash = MessageDigest.getInstance("SHA-256");
            hash.update(secret); return Arrays.copyOf(hash.digest(id.getBytes(StandardCharsets.UTF_8)), 16);
        } catch (java.security.NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }
    private static String key(byte[] handle) {
        return java.util.Base64.getEncoder().encodeToString(handle);
    }
    private synchronized Entry remember(ResourceStore.Node node, String path) {
        byte[] handle = digest(node.id);
        Entry entry = new Entry(node, path, handle); handles.put(key(handle), entry);
        if (handles.size() > 32768) handles.remove(handles.keySet().iterator().next());
        return entry;
    }
    private Entry knownEntry(byte[] handle) throws IOException {
        Entry known;
        synchronized (this) { known = handles.get(key(handle)); }
        if (known == null || !MessageDigest.isEqual(handle, known.handle)) throw new Failure(70);
        return known;
    }
    private Entry entry(byte[] handle) throws IOException {
        Entry known = knownEntry(handle);
        ResourceStore.Node current = files.path(files.store.root(), known.path, false);
        if (current == null || !current.id.equals(known.node.id)) throw new Failure(70);
        return remember(current, known.path);
    }
    private static String childPath(String parent, String name) {
        return parent.isEmpty() ? name : parent + "/" + name;
    }
    private static long fileId(ResourceStore.Node node) {
        try {
            return ByteBuffer.wrap(MessageDigest.getInstance("SHA-256")
                    .digest(node.id.getBytes(StandardCharsets.UTF_8))).getLong();
        } catch (java.security.NoSuchAlgorithmException e) { throw new AssertionError(e); }
    }
    private void attributes(Xdr out, ResourceStore.Node node) throws IOException {
        long size = files.size(node);
        out.integer(node.directory ? 2 : 1).integer(node.directory ? 0555 : 0444).integer(node.directory ? 2 : 1)
                .integer(65534).integer(65534).hyper(size).hyper(size).integer(0).integer(0).hyper(1).hyper(fileId(node));
        for (int i = 0; i < 3; i++)
            out.integer((int) (Math.max(0, node.modified) / 1000)).integer((int) (Math.max(0, node.modified) % 1000) * 1000000);
    }
    private void post(Xdr out, ResourceStore.Node node) throws IOException {
        out.bool(node != null); if (node != null) attributes(out, node);
    }
    private static byte[] record(DataInputStream input) throws IOException {
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        for (int fragments = 0; fragments < 64; fragments++) {
            int marker;
            try { marker = input.readInt(); }
            catch (EOFException e) { if (fragments == 0) return null; throw e; }
            int length = marker & 0x7fffffff;
            if (length > MAX_RECORD - bytes.size()) throw new IOException("RPC record too large");
            byte[] fragment = new byte[length]; input.readFully(fragment); bytes.write(fragment);
            if (marker < 0) return bytes.toByteArray();
        }
        throw new IOException("Too many RPC fragments");
    }
    @Override void serve(Peer peer, int localPort) throws IOException {
        Map<String, ReadOnlyFiles.OpenFile> open = new LinkedHashMap<>(16, .75f, true);
        try {
            DataInputStream input = new DataInputStream(peer.socket.getInputStream());
            DataOutputStream output = new DataOutputStream(peer.socket.getOutputStream());
            byte[] data;
            while ((data = record(input)) != null) {
                peer.touch();
                Xdr in = new Xdr(data);
                int xid = in.integer();
                if (in.integer() != 0) throw new IOException("Not an RPC call");
                if (in.integer() != 2) {
                    Xdr denied = new Xdr().integer(xid).integer(1).integer(1).integer(0).integer(2).integer(2);
                    send(output, denied.bytes()); continue;
                }
                int program = in.integer(), version = in.integer(), procedure = in.integer();
                int flavor = in.integer(); byte[] credentials = in.opaque(400);
                int verifierFlavor = in.integer(); byte[] verifier = in.opaque(400);
                boolean authenticated = flavor == 0 && credentials.length == 0 || validSys(flavor, credentials);
                if (!authenticated || verifierFlavor != 0 || verifier.length != 0
                        || program == NFS && procedure != 0 && flavor != 1) {
                    send(output, new Xdr().integer(xid).integer(1).integer(1).integer(1).integer(1).bytes());
                    continue;
                }
                Xdr reply = new Xdr().integer(xid).integer(1).integer(0).integer(0).integer(0);
                int expected = program == PORTMAP ? 2 : 3;
                if (program != NFS && program != MOUNT && program != PORTMAP) {
                    send(output, reply.integer(1).bytes()); continue;
                }
                if (version != expected) {
                    send(output, reply.integer(2).integer(expected).integer(expected).bytes()); continue;
                }
                if (program == PORTMAP && localPort != discoveryPort
                        || program == MOUNT && localPort != mountPort
                        || program == NFS && localPort != port()) {
                    send(output, reply.integer(1).bytes()); continue;
                }
                String method = program == NFS && procedure >= 0 && procedure < METHODS.length
                        ? METHODS[procedure] : (program == MOUNT ? "MOUNT/" : "RPC/") + procedure;
                boolean began = peer.begin("NFSv3");
                peer.received("NFSv3", data.length);
                int status = 0;
                long sent = 0;
                boolean interrupted = true;
                String path = "";
                try {
                    Xdr body = new Xdr();
                    int accept = 0;
                    try {
                        Xdr pathArgs = new Xdr(Arrays.copyOfRange(data, in.input.position(), data.length));
                        if (program == MOUNT && (procedure == 1 || procedure == 3)) path = pathArgs.string(1024);
                        else if (program == NFS && procedure > 0 && procedure < METHODS.length) {
                            byte[] handle = pathArgs.opaque(64);
                            synchronized (this) {
                                Entry known = handles.get(key(handle));
                                if (known != null) path = "/" + known.path;
                            }
                        }
                        if (program == PORTMAP) portmap(procedure, in, body);
                        else if (program == MOUNT) mount(procedure, in, body);
                        else nfs(procedure, in, body, open);
                        if (program != PORTMAP && body.size() >= 4 && procedure != 0
                                && !(program == MOUNT && procedure >= 2)) status = ByteBuffer.wrap(body.bytes()).getInt();
                    } catch (Failure e) {
                        status = e.status;
                        body = new Xdr();
                        if (e.status == -1) accept = 3; // PROC_UNAVAIL
                        else { body.integer(e.status); errorTail(program, procedure, body); }
                    } catch (Xdr.Malformed e) {
                        status = 22; accept = 4; body = new Xdr(); // GARBAGE_ARGS
                    } catch (IOException | RuntimeException e) {
                        status = 5; body = new Xdr().integer(5); errorTail(program, procedure, body);
                    }
                    peer.touch();
                    byte[] response = reply.integer(accept).raw(body.bytes()).bytes();
                    send(output, response); sent = response.length;
                    peer.sent("NFSv3", sent); interrupted = false;
                } finally {
                    if (began) peer.end("NFSv3", method, path, status, sent, interrupted);
                }
            }
        } finally {
            for (ReadOnlyFiles.OpenFile file : open.values()) try { file.close(); } catch (IOException ignored) {}
        }
    }
    private static boolean validSys(int flavor, byte[] credential) {
        if (flavor != 1) return false;
        try {
            Xdr in = new Xdr(credential); in.integer(); in.string(255); in.integer(); in.integer();
            long count = in.unsigned(); if (count > 16) return false;
            for (int i = 0; i < count; i++) in.integer();
            return in.input.remaining() == 0;
        } catch (IOException e) { return false; }
    }
    private static void send(DataOutputStream out, byte[] bytes) throws IOException {
        out.writeInt(0x80000000 | bytes.length); out.write(bytes); out.flush();
    }
    private static void errorTail(int program, int procedure, Xdr out) throws IOException {
        if (program != NFS || procedure == 0 || procedure == 1) return;
        out.bool(false);
        if (procedure == 2 || procedure >= 7 && procedure <= 15 || procedure == 21) out.bool(false);
        if (procedure == 14) out.bool(false).bool(false);
        if (procedure == 15) out.bool(false);
    }
    private void portmap(int procedure, Xdr in, Xdr out) throws IOException {
        if (procedure == 0) return;
        if (procedure == 1 || procedure == 2) { out.bool(false); return; }
        if (procedure == 3) {
            int program = in.integer(), version = in.integer(), transport = in.integer(); in.integer();
            out.integer(transport != 6 ? 0 : program == NFS && version == 3 ? port()
                    : program == MOUNT && version == 3 ? mountPort : program == PORTMAP && version == 2 ? discoveryPort : 0);
        } else if (procedure == 4) {
            out.bool(true).integer(PORTMAP).integer(2).integer(6).integer(discoveryPort)
                    .bool(true).integer(NFS).integer(3).integer(6).integer(port())
                    .bool(true).integer(MOUNT).integer(3).integer(6).integer(mountPort).bool(false);
        } else throw new Failure(-1);
    }
    private void mount(int procedure, Xdr in, Xdr out) throws IOException {
        if (procedure == 0 || procedure == 4) return;
        if (procedure == 1) {
            String path = in.string(1024);
            if (!path.startsWith("/")) throw new Failure(13);
            String relative = path.substring(1);
            if (relative.endsWith("/")) relative = relative.substring(0, relative.length() - 1);
            ResourceStore.Node node = files.path(files.store.root(), relative, false);
            if (node == null) throw new Failure(2);
            if (!node.directory) throw new Failure(20);
            out.integer(0).opaque(remember(node, relative).handle).integer(1).integer(1);
        } else if (procedure == 2) out.bool(false);
        else if (procedure == 3) in.string(1024);
        else if (procedure == 5) {
            out.bool(true).string("/").bool(false);
            for (ResourceStore.Node node : files.list(files.store.root()))
                if (node.directory) out.bool(true).string("/" + node.name).bool(false);
            out.bool(false);
        } else throw new Failure(-1);
    }
    private void nfs(int procedure, Xdr in, Xdr out, Map<String, ReadOnlyFiles.OpenFile> open) throws IOException {
        if (procedure < 0 || procedure > 21) throw new Failure(-1);
        if (procedure == 0) return;
        if (procedure == 2 || procedure >= 7 && procedure <= 15 || procedure == 21) throw new Failure(30);
        byte[] handle = in.opaque(64);
        // An open descriptor already identifies the authorized file. Re-resolving its
        // path for every READ scans SAF directories and limits video throughput.
        Entry entry = procedure == 6 && open.containsKey(key(handle)) ? knownEntry(handle) : entry(handle);
        ResourceStore.Node node = entry.node;
        switch (procedure) {
            case 1:
                out.integer(0); attributes(out, node); break;
            case 3: {
                if (!node.directory) throw new Failure(20);
                String name = in.string(1024);
                Entry child;
                if (name.equals(".")) child = entry;
                else if (name.equals("..")) {
                    int slash = entry.path.lastIndexOf('/');
                    String parent = slash < 0 ? "" : entry.path.substring(0, slash);
                    child = remember(files.path(files.store.root(), parent, false), parent);
                } else {
                    ResourceStore.Node found = files.lookup(node, name, false);
                    if (found == null) throw new Failure(2);
                    child = remember(found, childPath(entry.path, name));
                }
                out.integer(0).opaque(child.handle); post(out, child.node); post(out, node); break;
            }
            case 4:
                int requested = in.integer();
                out.integer(0); post(out, node); out.integer(requested & (node.directory ? 35 : 1)); break;
            case 5: throw new Failure(22);
            case 6: {
                if (node.directory) throw new Failure(21);
                long offset = in.hyper(), count = in.unsigned();
                if (offset < 0) throw new Failure(22);
                String key = key(entry.handle);
                ReadOnlyFiles.OpenFile file = open.get(key);
                if (file == null) {
                    file = files.open(node); open.put(key, file);
                    if (open.size() > 16) {
                        String oldest = open.keySet().iterator().next(); open.remove(oldest).close();
                    }
                }
                byte[] data = file.read(offset, (int) Math.min(count, ReadOnlyFiles.MAX_READ));
                out.integer(0); post(out, new ResourceStore.Node(node.id, node.name, false, file.size, node.modified, node.mime));
                out.integer(data.length).bool(offset >= file.size || data.length >= file.size - offset).opaque(data); break;
            }
            case 16: case 17: directory(procedure == 17, entry, in, out); break;
            case 18:
                out.integer(0); post(out, node);
                for (int i = 0; i < 6; i++) out.hyper(0);
                out.integer(0); break;
            case 19:
                out.integer(0); post(out, node);
                out.integer(ReadOnlyFiles.MAX_READ).integer(ReadOnlyFiles.MAX_READ).integer(4096)
                        .integer(0).integer(0).integer(4096).integer(65536).hyper(Long.MAX_VALUE)
                        .integer(0).integer(1000000).integer(0); break;
            case 20:
                out.integer(0); post(out, node);
                out.integer(1).integer(255).bool(true).bool(true).bool(false).bool(true); break;
            default: throw new Failure(-1);
        }
    }
    private void directory(boolean plus, Entry entry, Xdr in, Xdr out) throws IOException {
        if (!entry.node.directory) throw new Failure(20);
        long cookie = in.hyper(); byte[] verifier = in.fixed(8);
        long dirCount = in.unsigned(), maxCount = plus ? in.unsigned() : dirCount;
        List<ResourceStore.Node> nodes = new ArrayList<>(files.list(entry.node));
        nodes.sort(Comparator.comparing((ResourceStore.Node n) -> n.name).thenComparing(n -> n.id));
        long state = entry.node.modified;
        for (ResourceStore.Node node : nodes) state = state * 31 + fileId(node) + node.modified + node.size;
        byte[] current = ByteBuffer.allocate(8).putLong(state).array();
        if (cookie < 0 || cookie > nodes.size() || cookie != 0 && !MessageDigest.isEqual(verifier, current))
            throw new Failure(10003);
        out.integer(0); post(out, entry.node); out.raw(current);
        long budget = Math.min(maxCount, ReadOnlyFiles.MAX_READ);
        int index = (int) cookie;
        long names = 0;
        while (index < nodes.size()) {
            ResourceStore.Node node = nodes.get(index);
            Xdr item = new Xdr().bool(true).hyper(fileId(node)).string(node.name).hyper(index + 1L);
            int nameBytes = item.size();
            if (plus) {
                post(item, node); item.bool(true).opaque(remember(node, childPath(entry.path, node.name)).handle);
            }
            if (out.size() + item.size() + 8 > budget || plus && names + nameBytes > dirCount) break;
            out.raw(item.bytes()); names += nameBytes; index++;
        }
        if (index == cookie && index < nodes.size()) throw new Failure(10005);
        out.bool(false).bool(index == nodes.size());
    }
}
