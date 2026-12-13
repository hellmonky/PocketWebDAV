package dev.mobilewebdav.core;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.RandomAccessFile;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.file.Files;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class NfsServerTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private NfsServer server;
    private ProtocolTestStore store;
    private final ProtocolEvents events = new ProtocolEvents();
    private static final long OFFSET = 5L * 1024 * 1024 * 1024;
    @Before public void setup() throws Exception {
        store = new ProtocolTestStore(temp.newFolder());
        Files.write(new File(store.directory, "中文+.mp4").toPath(), new byte[]{1,2,3,4,5});
        try (RandomAccessFile file = new RandomAccessFile(new File(store.directory, "large.mkv"), "rw")) {
            file.seek(OFFSET); file.write(new byte[]{9,8,7});
        }
        server = new NfsServer(store.mounted(), 0, 0, events);
        server.start(InetAddress.getLoopbackAddress(), 0);
    }
    @After public void teardown() { server.close(); }
    private Xdr call(int port, int program, int procedure, Xdr args, boolean sys) throws Exception {
        Xdr auth = new Xdr().integer(0).string("test").integer(65534).integer(65534).integer(0);
        Xdr request = new Xdr().integer(123).integer(0).integer(2).integer(program).integer(program == 100000 ? 2 : 3)
                .integer(procedure).integer(sys ? 1 : 0).opaque(sys ? auth.bytes() : new byte[0])
                .integer(0).opaque(new byte[0]).raw(args.bytes());
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(3000);
            DataOutputStream out = new DataOutputStream(socket.getOutputStream());
            out.writeInt(0x80000000 | request.bytes().length); out.write(request.bytes()); out.flush();
            DataInputStream input = new DataInputStream(socket.getInputStream());
            int length = input.readInt() & 0x7fffffff;
            byte[] bytes = new byte[length]; input.readFully(bytes);
            Xdr response = new Xdr(bytes);
            assertEquals(123, response.integer()); assertEquals(1, response.integer());
            assertEquals(0, response.integer()); assertEquals(0, response.integer()); assertEquals(0, response.integer());
            assertEquals(0, response.integer()); return response;
        }
    }
    private byte[] mount() throws Exception {
        Xdr reply = call(server.mountPort(), 100005, 1, new Xdr().string("/Movies"), true);
        assertEquals(0, reply.integer()); return reply.opaque(64);
    }
    private byte[] lookup(byte[] parent, String name) throws Exception {
        Xdr reply = call(server.port(), 100003, 3, new Xdr().opaque(parent).string(name), true);
        assertEquals(0, reply.integer()); return reply.opaque(64);
    }
    @Test public void mountLookupAndOffsetReadsBeyondFourGiBWork() throws Exception {
        byte[] handle = lookup(mount(), "large.mkv");
        Xdr reply = call(server.port(), 100003, 6, new Xdr().opaque(handle).hyper(OFFSET).integer(128), true);
        assertEquals(0, reply.integer()); assertEquals(1, reply.integer()); reply.fixed(84);
        assertEquals(3, reply.integer()); assertEquals(1, reply.integer());
        assertArrayEquals(new byte[]{9,8,7}, reply.opaque(128));
    }
    @Test public void writesAndForgedHandlesAreRejected() throws Exception {
        byte[] handle = lookup(mount(), "中文+.mp4");
        for (int procedure : new int[]{2,7,8,9,10,11,12,13,14,15,21}) {
            Xdr reply = call(server.port(), 100003, procedure, new Xdr().opaque(handle), true);
            assertEquals(30, reply.integer());
        }
        Xdr reply = call(server.port(), 100003, 1, new Xdr().opaque(new byte[16]), true);
        assertEquals(70, reply.integer()); assertEquals(0, store.mutations.get());
    }
    @Test public void portmapperAdvertisesActualDataAndMountPorts() throws Exception {
        for (int program : new int[]{100003,100005}) {
            Xdr reply = call(server.discoveryPort(), 100000, 3,
                    new Xdr().integer(program).integer(3).integer(6).integer(0), false);
            assertEquals(program == 100003 ? server.port() : server.mountPort(), reply.integer());
        }
    }
    @Test public void readdirPlusAndInvalidCookiesAreHandled() throws Exception {
        byte[] root = mount();
        Xdr reply = call(server.port(), 100003, 17,
                new Xdr().opaque(root).hyper(0).raw(new byte[8]).integer(4096).integer(4096), true);
        assertEquals(0, reply.integer()); assertEquals(1, reply.integer()); reply.fixed(84); reply.fixed(8);
        int entries = 0;
        while (reply.integer() != 0) {
            reply.hyper(); assertFalse(reply.string(1024).isEmpty()); reply.hyper();
            assertEquals(1, reply.integer()); reply.fixed(84); assertEquals(1, reply.integer()); reply.opaque(64); entries++;
        }
        assertEquals(2, entries); assertEquals(1, reply.integer());
        reply = call(server.port(), 100003, 16,
                new Xdr().opaque(root).hyper(Long.MAX_VALUE).raw(new byte[8]).integer(4096), true);
        assertEquals(10003, reply.integer());
    }
    @Test public void directoryPaginationUsesStableCookiesAndDetectsChangedListings() throws Exception {
        for (int i = 0; i < 30; i++) Files.write(new File(store.directory, "item-" + i).toPath(), new byte[]{1});
        byte[] root = mount(), verifier = new byte[8];
        long cookie = 0;
        java.util.Set<String> names = new java.util.HashSet<>();
        boolean eof = false;
        for (int page = 0; page < 40 && !eof; page++) {
            Xdr reply = call(server.port(), 100003, 17,
                    new Xdr().opaque(root).hyper(cookie).raw(verifier).integer(300).integer(600), true);
            assertEquals(0, reply.integer()); assertEquals(1, reply.integer()); reply.fixed(84);
            verifier = reply.fixed(8);
            int entries = 0;
            while (reply.integer() != 0) {
                reply.hyper(); assertTrue(names.add(reply.string(1024))); cookie = reply.hyper();
                assertEquals(1, reply.integer()); reply.fixed(84); assertEquals(1, reply.integer()); reply.opaque(64);
                entries++;
            }
            assertTrue(entries > 0); eof = reply.integer() == 1;
        }
        assertTrue(eof); assertEquals(32, names.size());
        Files.write(new File(store.directory, "new").toPath(), new byte[]{1});
        Xdr changed = call(server.port(), 100003, 17,
                new Xdr().opaque(root).hyper(1).raw(verifier).integer(4096).integer(4096), true);
        assertEquals(10003, changed.integer());
        Xdr small = call(server.port(), 100003, 17,
                new Xdr().opaque(root).hyper(0).raw(new byte[8]).integer(1).integer(1), true);
        assertEquals(10005, small.integer());
    }
    @Test public void readTelemetryAndDescriptorCleanupFollowCompletedOutput() throws Exception {
        byte[] handle = lookup(mount(), "中文+.mp4");
        Xdr reply = call(server.port(), 100003, 6, new Xdr().opaque(handle).hyper(0).integer(5), true);
        assertEquals(0, reply.integer());
        assertTrue(events.read.await(3, java.util.concurrent.TimeUnit.SECONDS));
        assertFalse(events.interrupted);
        assertEquals("/Movies/中文+.mp4", events.path);
        assertEquals(0, events.active.get());
        assertTrue(events.sent.get() > 5); assertTrue(events.received.get() > 0);
        assertEquals(3, server.requestCount());
        server.close();
        // Workers close handles after their sockets are closed, independently of close() returning.
        for (int i = 0; i < 100 && store.opens.get() != store.closes.get(); i++) Thread.sleep(10);
        assertEquals(store.opens.get(), store.closes.get());
    }
    @Test public void persistentVideoReadsReuseDescriptorWithoutRepeatedProviderDirectoryScans() throws Exception {
        byte[] handle = lookup(mount(), "中文+.mp4");
        Xdr auth = new Xdr().integer(0).string("test").integer(65534).integer(65534).integer(0);
        try (Socket socket = new Socket("127.0.0.1", server.port())) {
            socket.setSoTimeout(3000);
            DataOutputStream output = new DataOutputStream(socket.getOutputStream());
            DataInputStream input = new DataInputStream(socket.getInputStream());
            int queries = -1;
            for (int i = 0; i < 30; i++) {
                int offset = i % 5;
                byte[] request = new Xdr().integer(i).integer(0).integer(2).integer(100003).integer(3).integer(6)
                        .integer(1).opaque(auth.bytes()).integer(0).opaque(new byte[0])
                        .opaque(handle).hyper(offset).integer(1).bytes();
                output.writeInt(0x80000000 | request.length); output.write(request); output.flush();
                byte[] reply = new byte[input.readInt() & 0x7fffffff]; input.readFully(reply);
                Xdr response = new Xdr(reply); response.fixed(24);
                assertEquals(0, response.integer()); assertEquals(1, response.integer()); response.fixed(84);
                assertEquals(1, response.integer()); response.integer();
                assertArrayEquals(new byte[]{(byte) (offset + 1)}, response.opaque(128));
                if (i == 0) queries = store.lookups.get();
                else assertEquals(queries, store.lookups.get());
                assertEquals(1, store.opens.get());
            }
        }
    }
}
