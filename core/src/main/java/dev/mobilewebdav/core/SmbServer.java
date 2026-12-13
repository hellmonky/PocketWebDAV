package dev.mobilewebdav.core;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** SMB 2.0.2 / 2.1 over direct TCP, NTLMv2 and mandatory HMAC-SHA256 signing. */
public final class SmbServer extends ReadOnlyTcpServer {
    private static final int DENIED = 0xc0000022, INVALID = 0xc000000d, UNSUPPORTED = 0xc00000bb;
    private static final int NOT_FOUND = 0xc0000034, NO_MORE = 0x80000006, MORE = 0xc0000016;
    private static final int MAX_FRAME = 256 * 1024;
    private static final String[] METHODS = {"NEGOTIATE","SESSION_SETUP","LOGOFF","TREE_CONNECT","TREE_DISCONNECT",
            "CREATE","CLOSE","FLUSH","READ","WRITE","LOCK","IOCTL","CANCEL","ECHO","QUERY_DIRECTORY",
            "CHANGE_NOTIFY","QUERY_INFO","SET_INFO","OPLOCK_BREAK"};
    private final String username, password;
    private final byte[] guid = new byte[16];
    private final SecureRandom random = new SecureRandom();

    public SmbServer(ResourceStore store, String username, String password, Listener listener) {
        super(store, listener); this.username = username; this.password = password; random.nextBytes(guid);
    }
    private static ByteBuffer buffer(int size) { return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN); }
    private static ByteBuffer wrap(byte[] bytes) { return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN); }
    private static final class Failure extends IOException {
        final int status;
        Failure(int status) { this.status = status; }
    }
    private static final class Open implements AutoCloseable {
        final ResourceStore.Node node;
        final String path;
        final byte[] id;
        final int tree;
        final ReadOnlyFiles.OpenFile file;
        List<ResourceStore.Node> listing;
        String pattern = "*";
        int index;
        final List<long[]> locks = new ArrayList<>();
        Open(ResourceStore.Node node, String path, byte[] id, int tree, ReadOnlyFiles.OpenFile file) {
            this.node = node; this.path = path; this.id = id; this.tree = tree; this.file = file;
        }
        long size() { return file == null ? 0 : file.size; }
        @Override public void close() throws IOException { if (file != null) file.close(); }
    }
    private static final class Completion {
        final String method, path;
        final int status, bytes;
        Completion(String method, String path, int status, int bytes) {
            this.method = method; this.path = path; this.status = status; this.bytes = bytes;
        }
    }
    private final class Session implements AutoCloseable {
        final Ntlm ntlm = new Ntlm(username, password);
        final Map<Integer, ResourceStore.Node> trees = new LinkedHashMap<>();
        final Map<String, Open> handles = new LinkedHashMap<>();
        long id = (random.nextLong() & Long.MAX_VALUE) | 1;
        long nextFile = 1;
        int nextTree = 1, dialect;
        boolean negotiated, authenticated;
        byte[] key;
        int responseTree;
        Open related;
        @Override public void close() {
            for (Open open : handles.values()) try { open.close(); } catch (IOException ignored) {}
            handles.clear(); trees.clear(); authenticated = false; key = null;
        }
    }
    @Override void serve(Peer peer, int localPort) throws IOException {
        try (Session session = new Session()) {
            DataInputStream input = new DataInputStream(peer.socket.getInputStream());
            DataOutputStream output = new DataOutputStream(peer.socket.getOutputStream());
            while (true) {
                int marker;
                try { marker = input.readInt(); } catch (EOFException e) { return; }
                if (marker == 0x85000000) continue;
                if ((marker >>> 24) != 0 || marker < 64 || marker > MAX_FRAME) throw new IOException("Invalid SMB frame");
                byte[] frame = new byte[marker]; input.readFully(frame); peer.touch();
                if (frame[0] == (byte) 0xff && frame[1] == 'S' && frame[2] == 'M' && frame[3] == 'B') {
                    if (frame[4] != 0x72) throw new IOException("SMB1 is disabled");
                    byte[] header = new byte[64]; ByteBuffer h = wrap(header);
                    h.putInt(0x424d53fe).putShort((short) 64);
                    byte[] legacy = response(header, 0, negotiateResponse(0x02ff), 0, 0);
                    output.writeInt(legacy.length); output.write(legacy); output.flush(); continue;
                }
                List<byte[]> responses = new ArrayList<>();
                List<byte[]> signingKeys = new ArrayList<>();
                List<Completion> completions = new ArrayList<>();
                int at = 0;
                session.related = null;
                int relatedTree = 0;
                boolean close = false;
                boolean delivered = false;
                try {
                while (at < frame.length) {
                    if (frame.length - at < 64 || wrap(frame).getInt(at) != 0x424d53fe
                            || wrap(frame).getShort(at + 4) != 64) throw new IOException("Invalid SMB header");
                    int next = wrap(frame).getInt(at + 20);
                    if (next != 0 && (next < 64 || (next & 7) != 0 || next > frame.length - at - 64))
                        throw new IOException("Invalid SMB compound offset");
                    int end = next == 0 ? frame.length : at + next;
                    byte[] request = Arrays.copyOfRange(frame, at, end);
                    ByteBuffer h = wrap(request);
                    int command = Short.toUnsignedInt(h.getShort(12)), flags = h.getInt(16);
                    if ((flags & 1) != 0 || (flags & 2) != 0) throw new IOException("Invalid SMB request flags");
                    if ((flags & 4) != 0) {
                        if (at == 0 || !session.authenticated) throw new IOException("Invalid related request");
                        // Verify the original signed bytes before substituting inherited identifiers.
                    } else { session.related = null; relatedTree = h.getInt(36); }
                    int status = 0;
                    boolean began = false;
                    byte[] body, signedWith = session.key;
                    String path = "";
                    session.responseTree = (flags & 4) != 0 ? relatedTree : h.getInt(36);
                    try {
                        if (command > 1) {
                            if (!session.authenticated || (flags & 4) == 0 && h.getLong(40) != session.id)
                                throw new Failure(DENIED);
                            if ((flags & 8) == 0 || !validSignature(request, session.key)) { close = true; throw new Failure(DENIED); }
                            began = peer.begin("SMB2.1");
                        }
                        if (command == 12) {
                            // Operations complete synchronously; CANCEL has no pending work and no reply.
                            if (began) {
                                peer.received("SMB2.1", request.length);
                                peer.end("SMB2.1", "CANCEL", "", 0, 0, false);
                            }
                            at = end;
                            if (next == 0) break;
                            continue;
                        }
                        body = dispatch(command, request, session);
                        if (command == 1 && session.authenticated) {
                            signedWith = session.key;
                            began = peer.begin("SMB2.1");
                        }
                        if (command == 1 && !session.authenticated) status = MORE;
                        relatedTree = session.responseTree;
                        if (session.related != null) path = session.related.path;
                    } catch (Failure e) {
                        status = e.status; body = error();
                    } catch (IOException | RuntimeException e) {
                        status = INVALID; body = error();
                    }
                    byte[] reply = response(request, status, body, session.responseTree, command == 0 ? 0 : session.id);
                    responses.add(reply); signingKeys.add(signedWith);
                    if (began) {
                        peer.received("SMB2.1", request.length);
                        completions.add(new Completion(command < METHODS.length ? METHODS[command] : "SMB/" + command,
                                path, status, reply.length));
                    }
                    at = end;
                    if (next == 0) break;
                    if (responses.size() >= 64) throw new IOException("Too many compound requests");
                }
                if (responses.isEmpty()) { delivered = true; continue; }
                int total = 0;
                for (int i = 0; i < responses.size(); i++) {
                    byte[] response = responses.get(i);
                    if (i < responses.size() - 1) {
                        response = Arrays.copyOf(response, (response.length + 7) & ~7);
                        wrap(response).putInt(20, response.length); responses.set(i, response);
                    }
                    if (signingKeys.get(i) != null) sign(response, signingKeys.get(i));
                    total += response.length;
                }
                peer.touch(); output.writeInt(total);
                for (byte[] response : responses) output.write(response);
                output.flush();
                if (!completions.isEmpty()) peer.sent("SMB2.1", total);
                delivered = true;
                if (close) return;
                } finally {
                    for (Completion completion : completions)
                        peer.end("SMB2.1", completion.method, completion.path, completion.status,
                                delivered ? completion.bytes : 0, !delivered);
                }
            }
        }
    }
    private static byte[] error() { return buffer(8).putShort((short) 9).putShort((short) 0).putInt(0).array(); }
    private static byte[] response(byte[] request, int status, byte[] body, int tree, long session) {
        byte[] reply = new byte[64 + body.length];
        ByteBuffer out = wrap(reply), in = wrap(request);
        out.putInt(0x424d53fe).putShort((short) 64).putShort(in.getShort(6)).putInt(status)
                .putShort(in.getShort(12)).putShort((short) Math.min(32, Math.max(1, Short.toUnsignedInt(in.getShort(14)))))
                .putInt(1 | (in.getInt(16) & 4)).putInt(0).putLong(in.getLong(24))
                .putInt(in.getInt(32)).putInt(tree).putLong(session);
        System.arraycopy(body, 0, reply, 64, body.length);
        return reply;
    }
    private static void sign(byte[] message, byte[] key) throws IOException {
        wrap(message).putInt(16, wrap(message).getInt(16) | 8);
        Arrays.fill(message, 48, 64, (byte) 0);
        System.arraycopy(Ntlm.hmac("HmacSHA256", key, message), 0, message, 48, 16);
    }
    private static boolean validSignature(byte[] message, byte[] key) throws IOException {
        byte[] supplied = Arrays.copyOfRange(message, 48, 64), copy = message.clone();
        Arrays.fill(copy, 48, 64, (byte) 0);
        return MessageDigest.isEqual(supplied, Arrays.copyOf(Ntlm.hmac("HmacSHA256", key, copy), 16));
    }
    private static void structure(byte[] request, int size, int minimum) throws IOException {
        if (request.length < 64 + minimum || Short.toUnsignedInt(wrap(request).getShort(64)) != size)
            throw new Failure(INVALID);
    }
    private static byte[] range(byte[] request, int offset, long length) throws IOException {
        if (length < 0 || length > MAX_FRAME || offset < 64 || offset > request.length - length)
            throw new Failure(INVALID);
        return Arrays.copyOfRange(request, offset, offset + (int) length);
    }
    private static String text(byte[] request, int offset, int length) throws IOException {
        if (length == 0) return "";
        if ((length & 1) != 0) throw new Failure(INVALID);
        return StandardCharsets.UTF_16LE.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(range(request, offset, length))).toString();
    }
    private byte[] dispatch(int command, byte[] request, Session s) throws IOException {
        ByteBuffer in = wrap(request);
        switch (command) {
            case 0: {
                structure(request, 36, 36);
                if (s.authenticated) throw new Failure(INVALID);
                int count = Short.toUnsignedInt(in.getShort(66));
                if (count < 1 || count > 64 || request.length < 100 + count * 2) throw new Failure(INVALID);
                int dialect = 0;
                for (int i = 0; i < count; i++) {
                    int offered = Short.toUnsignedInt(in.getShort(100 + 2 * i));
                    if (offered == 0x0202 || offered == 0x0210) dialect = Math.max(dialect, offered);
                }
                if (dialect == 0) throw new Failure(UNSUPPORTED);
                s.dialect = dialect; s.negotiated = true;
                return negotiateResponse(dialect);
            }
            case 1: {
                structure(request, 25, 24);
                if (!s.negotiated || s.authenticated) throw new Failure(INVALID);
                byte[] security = range(request, Short.toUnsignedInt(in.getShort(76)), Short.toUnsignedInt(in.getShort(78)));
                int type = wrap(Ntlm.token(security)).getInt(8);
                byte[] token;
                if (type == 1 && in.getLong(40) == 0) token = s.ntlm.challenge(security);
                else if (type == 3 && in.getLong(40) == s.id) {
                    try { s.key = s.ntlm.authenticate(security); }
                    catch (IOException e) { throw new Failure(0xc000006d); }
                    s.authenticated = true; token = Ntlm.spnego(0, null);
                } else throw new Failure(INVALID);
                return buffer(8 + token.length).putShort((short) 9).putShort((short) 0)
                        .putShort((short) 72).putShort((short) token.length).put(token).array();
            }
            case 2:
                structure(request, 4, 4); s.close(); return buffer(4).putShort((short) 4).array();
            case 3: {
                structure(request, 9, 8);
                String unc = text(request, Short.toUnsignedInt(in.getShort(68)), Short.toUnsignedInt(in.getShort(70)));
                String[] parts = unc.replace('\\', '/').split("/", -1);
                if (parts.length != 4 || !parts[0].isEmpty() || !parts[1].isEmpty() || parts[2].isEmpty())
                    throw new Failure(INVALID);
                ResourceStore.Node root = files.lookup(files.store.root(), parts[3], true);
                if (root == null || !root.directory) throw new Failure(0xc00000cc);
                if (s.trees.size() >= 32) throw new Failure(0xc000009a);
                s.responseTree = s.nextTree++; s.trees.put(s.responseTree, root);
                return buffer(16).putShort((short) 16).put((byte) 1).put((byte) 0).putInt(0).putInt(0).putInt(0x00120089).array();
            }
            case 4:
                structure(request, 4, 4); tree(s);
                for (Open open : new ArrayList<>(s.handles.values()))
                    if (open.tree == s.responseTree) { open.close(); s.handles.remove(key(open.id)); }
                s.trees.remove(s.responseTree); return buffer(4).putShort((short) 4).array();
            case 5: return create(request, s);
            case 6: {
                structure(request, 24, 24); Open open = handle(request, 72, s);
                byte[] result = fileDescription(open, 60, 6);
                open.close(); s.handles.remove(key(open.id)); return result;
            }
            case 7:
                structure(request, 24, 24); handle(request, 72, s);
                return buffer(4).putShort((short) 4).array();
            case 8: {
                structure(request, 49, 48); Open open = handle(request, 80, s);
                if (open.file == null) throw new Failure(0xc00000ba);
                long count = Integer.toUnsignedLong(in.getInt(68)), offset = in.getLong(72);
                int maximum = s.dialect == 0x0210 ? ReadOnlyFiles.MAX_READ : 65536;
                if (count > maximum || offset < 0) throw new Failure(INVALID);
                byte[] data = open.file.read(offset, (int) count);
                if (data.length == 0 && count != 0) throw new Failure(0xc0000011);
                return buffer(16 + data.length).putShort((short) 17).put((byte) 80).put((byte) 0)
                        .putInt(data.length).putInt(0).putInt(0).put(data).array();
            }
            case 9: case 17: throw new Failure(DENIED);
            case 10: {
                structure(request, 48, 48); Open open = handle(request, 72, s);
                int count = Short.toUnsignedInt(in.getShort(66));
                if (count < 1 || count > 64 || request.length < 88 + count * 24 || open.file == null)
                    throw new Failure(INVALID);
                List<long[]> pending = new ArrayList<>(open.locks);
                for (int i = 0; i < count; i++) {
                    int at = 88 + i * 24;
                    long offset = in.getLong(at), length = in.getLong(at + 8);
                    int flags = in.getInt(at + 16);
                    if (offset < 0 || length <= 0 || length > Long.MAX_VALUE - offset) throw new Failure(INVALID);
                    if ((flags & 2) != 0) throw new Failure(DENIED);
                    if (flags == 4) {
                        if (!pending.removeIf(lock -> lock[0] == offset && lock[1] == length)) throw new Failure(0xc000007e);
                    } else if (flags == 1 || flags == 17) pending.add(new long[]{offset, length});
                    else throw new Failure(INVALID);
                }
                if (pending.size() > 1024) throw new Failure(0xc000009a);
                open.locks.clear(); open.locks.addAll(pending); return buffer(4).putShort((short) 4).array();
            }
            case 11: throw new Failure(UNSUPPORTED);
            case 13: structure(request, 4, 4); return buffer(4).putShort((short) 4).array();
            case 14: return directory(request, s);
            case 15: throw new Failure(UNSUPPORTED);
            case 16: return info(request, s);
            default: throw new Failure(UNSUPPORTED);
        }
    }
    private byte[] negotiateResponse(int dialect) {
        byte[] security = Ntlm.mechanisms();
        int maximum = dialect == 0x0210 ? ReadOnlyFiles.MAX_READ : 65536;
        return buffer(64 + security.length).putShort((short) 65).putShort((short) 3).putShort((short) dialect)
                .putShort((short) 0).put(guid).putInt(dialect == 0x0210 ? 4 : 0)
                .putInt(maximum).putInt(maximum).putInt(65536).putLong(Ntlm.fileTime(System.currentTimeMillis()))
                .putLong(0).putShort((short) 128).putShort((short) security.length).putInt(0).put(security).array();
    }
    private ResourceStore.Node tree(Session s) throws IOException {
        ResourceStore.Node node = s.trees.get(s.responseTree);
        if (node == null) throw new Failure(0xc00000c9);
        return node;
    }
    private static String key(byte[] id) { return java.util.Base64.getEncoder().encodeToString(id); }
    private Open handle(byte[] request, int offset, Session s) throws IOException {
        tree(s);
        byte[] id = range(request, offset, 16);
        boolean inherited = true; for (byte b : id) if (b != (byte) 0xff) inherited = false;
        Open open = inherited && (wrap(request).getInt(16) & 4) != 0 ? s.related : s.handles.get(key(id));
        if (open == null || open.tree != s.responseTree) throw new Failure(0xc0000008);
        s.related = open; return open;
    }
    private byte[] create(byte[] request, Session s) throws IOException {
        structure(request, 57, 56); ByteBuffer in = wrap(request);
        ResourceStore.Node root = tree(s);
        int desired = in.getInt(88), disposition = in.getInt(100), options = in.getInt(104);
        if ((desired & (0x500d0116)) != 0 || disposition != 1 && disposition != 3
                || (options & 0x00001000) != 0) throw new Failure(DENIED);
        String path = text(request, Short.toUnsignedInt(in.getShort(108)), Short.toUnsignedInt(in.getShort(110)))
                .replace('\\', '/');
        if (path.endsWith("/")) path = path.substring(0, path.length() - 1);
        ResourceStore.Node node = files.path(root, path, true);
        if (node == null) throw new Failure(NOT_FOUND);
        if ((options & 1) != 0 && !node.directory) throw new Failure(0xc0000103);
        if ((options & 0x40) != 0 && node.directory) throw new Failure(0xc00000ba);
        if (s.handles.size() >= 64) throw new Failure(0xc000009a);
        ReadOnlyFiles.OpenFile file = node.directory ? null : files.open(node);
        byte[] id = buffer(16).putLong(s.id).putLong(s.nextFile++).array();
        Open open = new Open(node, path, id, s.responseTree, file);
        s.handles.put(key(id), open); s.related = open;
        ByteBuffer out = buffer(88).putShort((short) 89).put((byte) 0).put((byte) 0).putInt(1);
        times(out, node); out.putLong(allocation(open.size())).putLong(open.size())
                .putInt(attributes(node)).putInt(0).put(id).putInt(0).putInt(0);
        return out.array();
    }
    private static void times(ByteBuffer out, ResourceStore.Node node) {
        long time = Ntlm.fileTime(node.modified); for (int i = 0; i < 4; i++) out.putLong(time);
    }
    private static long allocation(long size) { return size > Long.MAX_VALUE - 4095 ? size : (size + 4095) & ~4095L; }
    private static int attributes(ResourceStore.Node node) { return node.directory ? 0x11 : 0x21; }
    private static byte[] fileDescription(Open open, int length, int start) {
        ByteBuffer out = buffer(length);
        if (start == 6) out.putShort((short) 60).putShort((short) 1).putInt(0);
        times(out, open.node); out.putLong(allocation(open.size())).putLong(open.size()).putInt(attributes(open.node));
        return out.array();
    }
    private static byte[] result(byte[] data) {
        return buffer(8 + data.length).putShort((short) 9).putShort((short) 72).putInt(data.length).put(data).array();
    }
    private byte[] info(byte[] request, Session s) throws IOException {
        structure(request, 41, 40); ByteBuffer in = wrap(request);
        Open open = handle(request, 88, s);
        int type = Byte.toUnsignedInt(request[66]), kind = Byte.toUnsignedInt(request[67]);
        byte[] data;
        if (type == 1) {
            ByteBuffer out;
            switch (kind) {
                case 4:
                    out = buffer(40); times(out, open.node); out.putInt(attributes(open.node)); data = out.array(); break;
                case 5:
                    data = standard(open); break;
                case 6: data = buffer(8).putLong(wrap(open.id).getLong(8)).array(); break;
                case 7: data = new byte[4]; break;
                case 8: data = buffer(4).putInt(0x00120089).array(); break;
                case 9: {
                    byte[] name = ("\\" + open.path.replace('/', '\\')).getBytes(StandardCharsets.UTF_16LE);
                    data = buffer(4 + name.length).putInt(name.length).put(name).array(); break;
                }
                case 14: data = new byte[8]; break;
                case 16: data = new byte[4]; break;
                case 18: {
                    byte[] name = ("\\" + open.path.replace('/', '\\')).getBytes(StandardCharsets.UTF_16LE);
                    out = buffer(100 + name.length); times(out, open.node);
                    out.putInt(attributes(open.node)).putInt(0).put(standard(open))
                            .putLong(wrap(open.id).getLong(8)).putInt(0).putInt(0x00120089)
                            .putLong(0).putInt(0).putInt(4095).putInt(name.length).put(name);
                    data = out.array(); break;
                }
                case 34: data = fileDescription(open, 56, 0); break;
                case 35: data = buffer(8).putInt(attributes(open.node)).putInt(0).array(); break;
                default: throw new Failure(UNSUPPORTED);
            }
        } else if (type == 2) {
            switch (kind) {
                case 1: {
                    byte[] name = "Pocket".getBytes(StandardCharsets.UTF_16LE);
                    data = buffer(18 + name.length).putLong(0).putInt(1).putInt(name.length).put((byte) 0)
                            .put((byte) 0).put(name).array(); break;
                }
                case 3: data = buffer(24).putLong(0).putLong(0).putInt(8).putInt(512).array(); break;
                case 4: data = buffer(8).putInt(7).putInt(0x20).array(); break;
                case 5: {
                    byte[] name = "SAF".getBytes(StandardCharsets.UTF_16LE);
                    data = buffer(12 + name.length).putInt(0x00080002).putInt(255).putInt(name.length).put(name).array(); break;
                }
                case 7: data = buffer(32).putLong(0).putLong(0).putLong(0).putInt(8).putInt(512).array(); break;
                default: throw new Failure(UNSUPPORTED);
            }
        } else throw new Failure(UNSUPPORTED);
        if (Integer.toUnsignedLong(in.getInt(68)) < data.length) throw new Failure(0xc0000023);
        return result(data);
    }
    private static byte[] standard(Open open) {
        return buffer(24).putLong(allocation(open.size())).putLong(open.size()).putInt(1).put((byte) 0)
                .put((byte) (open.node.directory ? 1 : 0)).putShort((short) 0).array();
    }
    private byte[] directory(byte[] request, Session s) throws IOException {
        structure(request, 33, 32); ByteBuffer in = wrap(request);
        Open open = handle(request, 72, s);
        if (!open.node.directory) throw new Failure(0xc0000103);
        int kind = Byte.toUnsignedInt(request[66]), flags = Byte.toUnsignedInt(request[67]);
        int prefix;
        switch (kind) {
            case 1: prefix = 64; break;
            case 2: prefix = 68; break;
            case 3: prefix = 94; break;
            case 12: prefix = 12; break;
            case 37: prefix = 104; break;
            case 38: prefix = 80; break;
            default: throw new Failure(UNSUPPORTED);
        }
        String pattern = text(request, Short.toUnsignedInt(in.getShort(88)), Short.toUnsignedInt(in.getShort(90)));
        if (open.listing == null || (flags & 0x11) != 0) {
            open.listing = new ArrayList<>(files.list(open.node));
            open.listing.sort(java.util.Comparator.comparing((ResourceStore.Node n) -> n.name));
            open.index = 0;
            if (!pattern.isEmpty()) open.pattern = pattern;
        }
        if ((flags & 4) != 0) {
            long index = Integer.toUnsignedLong(in.getInt(68));
            if (index > open.listing.size()) throw new Failure(INVALID);
            open.index = (int) index;
        }
        long requested = Integer.toUnsignedLong(in.getInt(92));
        int maximum = (int) Math.min(requested, s.dialect == 0x0210 ? ReadOnlyFiles.MAX_READ : 65536);
        if (maximum < prefix) throw new Failure(0xc0000023);
        List<byte[]> entries = new ArrayList<>();
        int length = 0, index = open.index;
        Pattern filter = wildcard(open.pattern);
        while (index < open.listing.size()) {
            ResourceStore.Node node = open.listing.get(index);
            if (!filter.matcher(node.name).matches()) { index++; continue; }
            byte[] name = node.name.getBytes(StandardCharsets.UTF_16LE);
            int size = (prefix + name.length + 7) & ~7;
            if (length + size > maximum) break;
            ByteBuffer item = buffer(size).putInt(size).putInt(index);
            if (kind == 12) item.putInt(name.length);
            else {
                times(item, node);
                long fileSize = files.size(node);
                item.putLong(fileSize).putLong(allocation(fileSize)).putInt(attributes(node)).putInt(name.length);
                if (kind != 1) item.putInt(0);
                if (kind == 3 || kind == 37) item.put((byte) 0).put((byte) 0).put(new byte[24]);
                if (kind == 37) item.putShort((short) 0).putLong(node.id.hashCode());
                if (kind == 38) item.putInt(0).putLong(node.id.hashCode());
            }
            item.position(prefix); item.put(name); entries.add(item.array()); length += size; index++;
            if ((flags & 2) != 0) break;
        }
        if (entries.isEmpty()) {
            open.index = index;
            throw new Failure(index >= open.listing.size() ? NO_MORE : 0xc0000023);
        }
        wrap(entries.get(entries.size() - 1)).putInt(0, 0);
        ByteBuffer data = buffer(length); for (byte[] entry : entries) data.put(entry);
        open.index = index;
        return result(data.array());
    }
    private static Pattern wildcard(String value) throws IOException {
        if (value.indexOf('/') >= 0 || value.indexOf('\\') >= 0 || value.length() > 255) throw new Failure(INVALID);
        if (value.equals("*.*")) value = "*";
        StringBuilder regex = new StringBuilder();
        for (char ch : value.toCharArray())
            regex.append(ch == '*' || ch == '<' ? ".*" : ch == '?' || ch == '>' ? "." : ch == '"' ? "\\.?" : Pattern.quote(String.valueOf(ch)));
        return Pattern.compile(regex.toString(), Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);
    }
}
