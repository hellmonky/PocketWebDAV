package dev.mobilewebdav.core;

import com.hierynomus.msdtyp.AccessMask;
import com.hierynomus.mssmb2.SMB2CreateDisposition;
import com.hierynomus.mssmb2.SMB2CreateOptions;
import com.hierynomus.mssmb2.SMB2Dialect;
import com.hierynomus.mssmb2.SMB2ShareAccess;
import com.hierynomus.mssmb2.SMBApiException;
import com.hierynomus.smbj.SMBClient;
import com.hierynomus.smbj.SmbConfig;
import com.hierynomus.smbj.auth.AuthenticationContext;
import com.hierynomus.smbj.connection.Connection;
import com.hierynomus.smbj.session.Session;
import com.hierynomus.smbj.share.DiskShare;
import java.io.File;
import java.io.RandomAccessFile;
import java.net.InetAddress;
import java.nio.file.Files;
import java.util.Collections;
import java.util.EnumSet;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

/** Interoperability tests use an independently implemented SMB client and its signature verification. */
public class SmbServerTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();
    private SmbServer server;
    private ProtocolTestStore store;
    private final ProtocolEvents events = new ProtocolEvents();
    private byte[] video;
    private static final long OFFSET = 5L * 1024 * 1024 * 1024;
    @Before public void setup() throws Exception {
        store = new ProtocolTestStore(temp.newFolder());
        video = new byte[512 * 1024 + 17];
        for (int i = 0; i < video.length; i++) video[i] = (byte) (i * 31 + 7);
        Files.write(new File(store.directory, "中文 空格+.mp4").toPath(), video);
        try (RandomAccessFile file = new RandomAccessFile(new File(store.directory, "large.mkv"), "rw")) {
            file.seek(OFFSET); file.write(new byte[]{9,8,7,6,5});
        }
        server = new SmbServer(store.mounted(), "viewer", "pass12345", events);
        server.start(InetAddress.getLoopbackAddress(), 0);
    }
    @After public void teardown() { server.close(); }
    private SMBClient client(SMB2Dialect dialect) {
        return new SMBClient(SmbConfig.builder().withDialects(dialect).withSigningRequired(true)
                .withDfsEnabled(false).withTimeout(5, TimeUnit.SECONDS).withSoTimeout(5, TimeUnit.SECONDS).build());
    }
    private Session authenticate(Connection connection, String password) throws Exception {
        return connection.authenticate(new AuthenticationContext("viewer", password.toCharArray(), ""));
    }
    private com.hierynomus.smbj.share.File open(DiskShare share, String name) {
        return share.openFile(name, EnumSet.of(AccessMask.FILE_READ_DATA, AccessMask.FILE_READ_ATTRIBUTES),
                EnumSet.noneOf(com.hierynomus.msfscc.FileAttributes.class), EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ),
                SMB2CreateDisposition.FILE_OPEN, EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE));
    }
    @Test public void signedClientBrowsesUnicodeAndReadsFullVideoAndRepeatedSeeks() throws Exception {
        try (SMBClient client = client(SMB2Dialect.SMB_2_1);
             Connection connection = client.connect("127.0.0.1", server.port());
             Session session = authenticate(connection, "pass12345");
             DiskShare share = (DiskShare) session.connectShare("Movies")) {
            assertEquals(2, share.list("").size());
            assertEquals(video.length, share.getFileInformation("中文 空格+.mp4").getStandardInformation().getEndOfFile());
            try (com.hierynomus.smbj.share.File file = open(share, "中文 空格+.mp4")) {
                byte[] result = new byte[video.length];
                int offset = 0;
                while (offset < result.length) {
                    int n = file.read(result, offset, offset, Math.min(65536, result.length - offset));
                    assertTrue(n > 0); offset += n;
                }
                assertArrayEquals(video, result);
                for (int at : new int[]{400000, 12, 200000, 0}) {
                    byte[] part = new byte[97]; assertEquals(97, file.read(part, at));
                    assertArrayEquals(java.util.Arrays.copyOfRange(video, at, at + 97), part);
                }
            }
        }
        assertEquals(0, store.mutations.get());
        assertEquals(store.opens.get(), store.closes.get());
    }
    @Test public void offsetsBeyondFourGiBAndSmb202FallbackWork() throws Exception {
        for (SMB2Dialect dialect : new SMB2Dialect[]{SMB2Dialect.SMB_2_1, SMB2Dialect.SMB_2_0_2}) {
            try (SMBClient client = client(dialect); Connection connection = client.connect("127.0.0.1", server.port());
                 Session session = authenticate(connection, "pass12345");
                 DiskShare share = (DiskShare) session.connectShare("movies");
                 com.hierynomus.smbj.share.File file = open(share, "large.mkv")) {
                byte[] tail = new byte[9]; assertEquals(5, file.read(tail, OFFSET));
                assertArrayEquals(new byte[]{9,8,7,6,5,0,0,0,0}, tail);
            }
        }
    }
    @Test public void wrongPasswordCannotOpenFiles() throws Exception {
        try (SMBClient client = client(SMB2Dialect.SMB_2_1); Connection connection = client.connect("127.0.0.1", server.port())) {
            assertThrows(SMBApiException.class, () -> authenticate(connection, "wrongpass"));
        }
        assertEquals(0, store.opens.get());
    }
    @Test public void mutationsAreDeniedEvenWhenUnderlyingMountIsWritable() throws Exception {
        try (SMBClient client = client(SMB2Dialect.SMB_2_1); Connection connection = client.connect("127.0.0.1", server.port());
             Session session = authenticate(connection, "pass12345"); DiskShare share = (DiskShare) session.connectShare("Movies")) {
            assertThrows(SMBApiException.class, () -> share.mkdir("new"));
            assertThrows(SMBApiException.class, () -> share.rm("large.mkv"));
            try (com.hierynomus.smbj.share.File file = open(share, "large.mkv")) {
                assertThrows(SMBApiException.class, () -> file.write(new byte[]{1}, 0));
                assertThrows(SMBApiException.class, () -> file.setLength(0));
            }
            assertThrows(SMBApiException.class, () -> open(share, "..\\outside"));
        }
        assertEquals(0, store.mutations.get());
        assertEquals(OFFSET + 5, new File(store.directory, "large.mkv").length());
    }
    @Test public void ntPasswordHashMatchesPublishedMd4Vectors() {
        assertEquals("31d6cfe0d16ae931b73c59d7e0c089c0", hex(Ntlm.md4(new byte[0])));
        assertEquals("a448017aaf21d8525fc10ae87aa6729d", hex(Ntlm.md4("abc".getBytes(java.nio.charset.StandardCharsets.US_ASCII))));
    }
    @Test public void independentClientsPaginateAndSeekConcurrently() throws Exception {
        for (int i = 0; i < 200; i++)
            Files.write(new File(store.directory, String.format("entry-%03d.txt", i)).toPath(), new byte[]{(byte) i});
        java.util.concurrent.ExecutorService workers = java.util.concurrent.Executors.newFixedThreadPool(4);
        try {
            java.util.List<java.util.concurrent.Future<?>> jobs = new java.util.ArrayList<>();
            for (int i = 0; i < 4; i++) {
                final int position = 10000 * i;
                jobs.add(workers.submit(() -> {
                    try (SMBClient client = new SMBClient(SmbConfig.builder().withDialects(SMB2Dialect.SMB_2_1)
                            .withSigningRequired(true).withDfsEnabled(false).withTransactBufferSize(1024)
                            .withTimeout(5, TimeUnit.SECONDS).build());
                         Connection connection = client.connect("127.0.0.1", server.port());
                         Session session = authenticate(connection, "pass12345");
                         DiskShare share = (DiskShare) session.connectShare("Movies");
                         com.hierynomus.smbj.share.File file = open(share, "中文 空格+.mp4")) {
                        assertEquals(202, share.list("").size());
                        assertEquals(200, share.list("", "*.txt").size());
                        byte[] part = new byte[1024];
                        assertEquals(part.length, file.read(part, position));
                        assertArrayEquals(java.util.Arrays.copyOfRange(video, position, position + part.length), part);
                    } catch (Exception e) { throw new RuntimeException(e); }
                }));
            }
            for (java.util.concurrent.Future<?> job : jobs) job.get(15, TimeUnit.SECONDS);
        } finally { workers.shutdownNow(); }
        assertEquals(store.opens.get(), store.closes.get());
    }

    @Test public void unsignedAndAlteredPacketsAreDeniedAfterRealNtlmLogin() throws Exception {
        for (boolean unsigned : new boolean[]{true, false}) {
            try (WireProxy proxy = new WireProxy(server.port(), unsigned);
                 SMBClient client = client(SMB2Dialect.SMB_2_1);
                 Connection connection = client.connect("127.0.0.1", proxy.port())) {
                Session session = authenticate(connection, "pass12345");
                com.hierynomus.mssmb2.messages.SMB2Echo echo =
                        new com.hierynomus.mssmb2.messages.SMB2Echo(SMB2Dialect.SMB_2_1);
                echo.getHeader().setSessionId(session.getSessionId());
                try {
                    com.hierynomus.mssmb2.SMB2Packet response = session.send(echo).get(5, TimeUnit.SECONDS);
                    assertEquals(0xc0000022L, response.getHeader().getStatusCode());
                } catch (java.util.concurrent.ExecutionException e) {
                    // The server also closes the rejected connection; its signed error may lose this race.
                    assertNotNull(e.getCause());
                }
                assertTrue(proxy.rejected.await(5, TimeUnit.SECONDS));
                assertEquals(0xc0000022, proxy.status);
            }
        }
        assertEquals(0, store.opens.get());
    }
    @Test public void telemetryIncludesSignedReadAndLogoffAfterTheirOutput() throws Exception {
        try (SMBClient client = client(SMB2Dialect.SMB_2_1); Connection connection = client.connect("127.0.0.1", server.port());
             Session session = authenticate(connection, "pass12345"); DiskShare share = (DiskShare) session.connectShare("Movies");
             com.hierynomus.smbj.share.File file = open(share, "中文 空格+.mp4")) {
            assertEquals(97, file.read(new byte[97], 12));
            assertTrue(events.read.await(3, TimeUnit.SECONDS));
            assertFalse(events.interrupted);
            assertEquals("中文 空格+.mp4", events.path);
        }
        assertTrue(events.logoff.await(3, TimeUnit.SECONDS));
        assertEquals(0, events.active.get());
        assertTrue(events.sent.get() > 97); assertTrue(events.received.get() > 0);
        assertTrue(server.requestCount() >= 6);
        assertEquals(store.opens.get(), store.closes.get());
    }
    @Test public void cancelHasNoReplyAndRelatedCompoundEchoResponsesAreSigned() throws Exception {
        for (int mode : new int[]{3, 4}) {
            try (WireProxy proxy = new WireProxy(server.port(), mode);
                 SMBClient client = client(SMB2Dialect.SMB_2_1);
                 Connection connection = client.connect("127.0.0.1", proxy.port());
                 Session session = authenticate(connection, "pass12345")) {
                proxy.signingKey = session.getSessionContext().getSessionKey().getEncoded();
                com.hierynomus.mssmb2.messages.SMB2Echo echo =
                        new com.hierynomus.mssmb2.messages.SMB2Echo(SMB2Dialect.SMB_2_1);
                echo.getHeader().setSessionId(session.getSessionId());
                com.hierynomus.mssmb2.SMB2Packet response = session.send(echo).get(5, TimeUnit.SECONDS);
                assertEquals(0, response.getHeader().getStatusCode());
                assertTrue(proxy.rejected.await(3, TimeUnit.SECONDS));
                if (mode == 4) assertTrue(proxy.compoundVerified);
            }
        }
    }

    /** Leaves independent authentication untouched, then alters one signed ECHO on the wire. */
    private static final class WireProxy implements AutoCloseable {
        final java.net.ServerSocket listen = new java.net.ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        final java.util.concurrent.CountDownLatch rejected = new java.util.concurrent.CountDownLatch(1);
        volatile java.net.Socket downstream, upstream;
        volatile int status;
        volatile byte[] signingKey;
        volatile boolean compoundVerified;
        final int mode;
        WireProxy(int destination, boolean unsigned) throws Exception { this(destination, unsigned ? 1 : 2); }
        WireProxy(int destination, int mode) throws Exception {
            this.mode = mode;
            Thread accept = new Thread(() -> {
                try {
                    downstream = listen.accept(); upstream = new java.net.Socket("127.0.0.1", destination);
                    Thread responses = new Thread(() -> relay(upstream, downstream, false), "proxy-replies");
                    responses.setDaemon(true); responses.start();
                    relay(downstream, upstream, true);
                } catch (java.io.IOException ignored) {}
            }, "proxy-requests");
            accept.setDaemon(true); accept.start();
        }
        int port() { return listen.getLocalPort(); }
        void relay(java.net.Socket source, java.net.Socket target, boolean requests) {
            try {
                java.io.DataInputStream input = new java.io.DataInputStream(source.getInputStream());
                java.io.DataOutputStream output = new java.io.DataOutputStream(target.getOutputStream());
                while (true) {
                    int size = input.readInt();
                    if (size < 64 || size > 256 * 1024) throw new java.io.IOException("Invalid proxy frame");
                    byte[] bytes = new byte[size]; input.readFully(bytes);
                    java.nio.ByteBuffer header = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN);
                    if (header.getShort(12) == 13) {
                        if (requests) {
                            if (mode == 1) header.putInt(16, header.getInt(16) & ~8);
                            else if (mode == 2) bytes[32] ^= 1;
                            else if (mode == 3) {
                                byte[] cancel = bytes.clone();
                                java.nio.ByteBuffer.wrap(cancel).order(java.nio.ByteOrder.LITTLE_ENDIAN).putShort(12, (short) 12);
                                signature(cancel, signingKey);
                                output.writeInt(cancel.length); output.write(cancel); output.flush();
                            } else {
                                byte[] first = java.util.Arrays.copyOf(bytes, (bytes.length + 7) & ~7);
                                java.nio.ByteBuffer.wrap(first).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(20, first.length);
                                byte[] second = bytes.clone();
                                java.nio.ByteBuffer inherited = java.nio.ByteBuffer.wrap(second).order(java.nio.ByteOrder.LITTLE_ENDIAN);
                                inherited.putInt(16, 12).putInt(36, -1).putLong(40, -1).putLong(24, header.getLong(24) + 1);
                                signature(first, signingKey); signature(second, signingKey);
                                bytes = new byte[first.length + second.length];
                                System.arraycopy(first, 0, bytes, 0, first.length);
                                System.arraycopy(second, 0, bytes, first.length, second.length);
                            }
                        } else {
                            status = header.getInt(8);
                            if (mode == 4) {
                                int next = header.getInt(20);
                                if (next >= 64 && next < bytes.length) {
                                    byte[] first = java.util.Arrays.copyOfRange(bytes, 0, next);
                                    byte[] second = java.util.Arrays.copyOfRange(bytes, next, bytes.length);
                                    compoundVerified = signed(first, signingKey) && signed(second, signingKey)
                                            && java.nio.ByteBuffer.wrap(second).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt(8) == 0;
                                }
                            }
                            rejected.countDown();
                        }
                    }
                    output.writeInt(bytes.length); output.write(bytes); output.flush();
                }
            } catch (java.io.IOException ignored) {}
        }
        static void signature(byte[] packet, byte[] key) throws java.io.IOException {
            try {
                java.util.Arrays.fill(packet, 48, 64, (byte) 0);
                javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
                mac.init(new javax.crypto.spec.SecretKeySpec(key, "HmacSHA256"));
                System.arraycopy(mac.doFinal(packet), 0, packet, 48, 16);
            } catch (java.security.GeneralSecurityException e) { throw new java.io.IOException(e); }
        }
        static boolean signed(byte[] packet, byte[] key) throws java.io.IOException {
            byte[] expected = java.util.Arrays.copyOfRange(packet, 48, 64);
            signature(packet, key);
            return java.security.MessageDigest.isEqual(expected, java.util.Arrays.copyOfRange(packet, 48, 64));
        }
        @Override public void close() throws java.io.IOException {
            listen.close();
            if (downstream != null) downstream.close();
            if (upstream != null) upstream.close();
        }
    }
    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder();
        for (byte b : bytes) result.append(String.format("%02x", b & 255));
        return result.toString();
    }
}
