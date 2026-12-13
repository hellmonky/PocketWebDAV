package dev.mobilewebdav.core;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

public class ReadOnlyLifecycleTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private ResourceStore store() throws IOException { return new ProtocolTestStore(temp.newFolder()).mounted(); }

    @Test public void stopAndDeviceDisableReleasePartialConnectionsForBothProtocols() throws Exception {
        for (boolean nfs : new boolean[]{false, true}) {
            try (ShareServer server = nfs ? new NfsServer(store(), 0, 0, null)
                    : new SmbServer(store(), "viewer", "pass12345", null)) {
                server.start(InetAddress.getLoopbackAddress(), 0);
                int port = server.port();
                try (Socket client = new Socket("127.0.0.1", port)) {
                    client.setSoTimeout(3000);
                    client.getOutputStream().write(0); client.getOutputStream().flush();
                    server.setClientEnabled("127.0.0.1", false);
                    assertFalse(server.isClientEnabled("127.0.0.1"));
                    assertClosed(client);
                }
                server.setClientEnabled("127.0.0.1", true);
                assertTrue(server.isClientEnabled("127.0.0.1"));
                try (Socket client = new Socket("127.0.0.1", port)) {
                    client.setSoTimeout(3000);
                    server.close(); assertClosed(client);
                }
                assertRebindable(port);
                assertThrows(IOException.class, () -> server.start(InetAddress.getLoopbackAddress(), 0));
            }
        }
    }

    @Test public void nfsStartupFailureRollsBackDataPortAndStopReleasesAllThreePorts() throws Exception {
        int dataPort;
        try (ServerSocket probe = new ServerSocket(0)) { dataPort = probe.getLocalPort(); }
        try (ServerSocket occupied = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
             NfsServer server = new NfsServer(store(), occupied.getLocalPort(), -1, null)) {
            assertThrows(IOException.class, () -> server.start(InetAddress.getLoopbackAddress(), dataPort));
            assertRebindable(dataPort);
        }
        NfsServer server = new NfsServer(store(), 0, 0, null);
        server.start(InetAddress.getLoopbackAddress(), 0);
        int[] ports = {server.port(), server.mountPort(), server.discoveryPort()};
        server.close();
        for (int port : ports) assertRebindable(port);
    }

    @Test public void oversizedAndMalformedFramesDoNotStopEitherListener() throws Exception {
        try (NfsServer nfs = new NfsServer(store(), 0, -1, null);
             SmbServer smb = new SmbServer(store(), "viewer", "pass12345", null)) {
            for (ShareServer server : new ShareServer[]{nfs, smb}) {
                server.start(InetAddress.getLoopbackAddress(), 0);
                for (int marker : new int[]{300000 | (server == nfs ? 0x80000000 : 0),
                        server == nfs ? 0x80000004 : 64}) {
                    try (Socket socket = new Socket("127.0.0.1", server.port())) {
                        socket.setSoTimeout(3000);
                        DataOutputStream out = new DataOutputStream(socket.getOutputStream());
                        out.writeInt(marker);
                        if ((marker & 0x7fffffff) < 256 * 1024) out.write(new byte[marker & 0x7fffffff]);
                        out.flush(); assertClosed(socket);
                    }
                }
                try (Socket socket = new Socket("127.0.0.1", server.port())) { assertTrue(socket.isConnected()); }
            }
        }
    }
    @Test public void unusableRandomAccessHandlesAreClosedBeforeBeingRejected() throws Exception {
        for (boolean seekable : new boolean[]{false, true}) {
            java.util.concurrent.atomic.AtomicInteger closes = new java.util.concurrent.atomic.AtomicInteger();
            ResourceStore source = new ResourceStore() {
                @Override public Node root() { return new Node("root", "root", true, 0, 0, null); }
                @Override public Node child(Node parent, String name) { return null; }
                @Override public java.util.List<Node> children(Node parent) { return java.util.Collections.emptyList(); }
                @Override public ReadHandle open(Node node) {
                    return new ReadHandle() {
                        @Override public java.io.InputStream stream() { return new java.io.ByteArrayInputStream(new byte[0]); }
                        @Override public long size() { return -1; }
                        @Override public boolean seekable() { return seekable; }
                        @Override public void seek(long offset) {}
                        @Override public void close() { closes.incrementAndGet(); }
                    };
                }
            };
            assertThrows(IOException.class, () -> new ReadOnlyFiles(source)
                    .open(new ResourceStore.Node("file", "file", false, -1, 0, null)));
            assertEquals(1, closes.get());
        }
    }
    /**
     * Rebinding proves the port was released. The retry and SO_REUSEADDR cover the
     * platform difference: a busy Linux host can still report the just-closed port as
     * in use, while a leaked listener keeps failing and is reported.
     */
    private static void assertRebindable(int port) throws IOException {
        IOException failure = null;
        for (int attempt = 0; attempt < 40; attempt++) {
            try (ServerSocket rebound = new ServerSocket()) {
                rebound.setReuseAddress(true);
                rebound.bind(new java.net.InetSocketAddress(InetAddress.getLoopbackAddress(), port));
                assertEquals(port, rebound.getLocalPort());
                return;
            } catch (IOException e) {
                failure = e;
                try { Thread.sleep(50); }
                catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw failure;
                }
            }
        }
        throw failure;
    }

    private static void assertClosed(Socket socket) throws IOException {
        try { assertEquals(-1, new DataInputStream(socket.getInputStream()).read()); }
        catch (java.net.SocketException e) { /* TCP reset also means the server closed it. */ }
    }
}
