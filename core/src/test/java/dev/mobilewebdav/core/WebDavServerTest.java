package dev.mobilewebdav.core;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.w3c.dom.Document;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.xml.parsers.DocumentBuilderFactory;
import static org.junit.Assert.*;

/** End-to-end requests go through real TCP sockets and the production transport. */
public class WebDavServerTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();
    private static final String AUTH = "Basic " + Base64.getEncoder()
            .encodeToString("webdav:testpass123".getBytes(StandardCharsets.UTF_8));
    private WebDavServer server;
    private File directory;
    private byte[] video;
    private FileStore store;

    @Before public void setUp() throws Exception {
        directory = temporary.newFolder("share");
        video = new byte[1024 * 1024 + 23];
        for (int i = 0; i < video.length; i++) video[i] = (byte) (i * 31 + 7);
        Files.write(new File(directory, "video.mp4").toPath(), video);
        Files.write(new File(directory, "中文 空格+&.mkv").toPath(), new byte[]{1, 2, 3});
        Files.write(new File(directory, "<script>.txt").toPath(), new byte[]{4});
        Files.write(new File(directory, "empty.mp4").toPath(), new byte[0]);
        File nested = new File(directory, "电影");
        assertTrue(nested.mkdir());
        Files.write(new File(nested, "nested.mp4").toPath(), new byte[]{8, 9});
        store = new FileStore(directory);
        server = new WebDavServer(store, "webdav", "testpass123", null);
        server.start(InetAddress.getLoopbackAddress(), 0);
    }

    @After public void tearDown() { server.close(); }

    @Test public void authenticationProtectsEveryMethod() throws Exception {
        for (String method : Arrays.asList("GET", "HEAD", "PROPFIND", "OPTIONS")) {
            Reply reply = exchange(method, "/", "", null, false);
            assertEquals(401, reply.status);
            assertTrue(reply.headers.get("www-authenticate").contains("Basic"));
        }
        assertEquals(401, raw("GET / HTTP/1.1\r\nAuthorization: Basic !!!!\r\n\r\n").status);
        assertEquals(200, exchange("OPTIONS", "/", "", null, true).status);
        assertEquals("1", exchange("OPTIONS", "/", "", null, true).headers.get("dav"));
    }

    @Test public void fullVideoStreamsByteForByte() throws Exception {
        Reply reply = exchange("GET", "/video.mp4", "", null, true);
        assertEquals(200, reply.status);
        assertArrayEquals(video, reply.body);
        assertEquals(Long.toString(video.length), reply.headers.get("content-length"));
        assertEquals("bytes", reply.headers.get("accept-ranges"));
        assertEquals("video/mp4", reply.headers.get("content-type"));
    }

    @Test public void headHasLengthAndNoBodyAndIgnoresRange() throws Exception {
        Reply reply = exchange("HEAD", "/video.mp4", "Range: bytes=5-9\r\n", null, true);
        assertEquals(200, reply.status);
        assertEquals(Integer.toString(video.length), reply.headers.get("content-length"));
        assertEquals(0, reply.body.length);
    }

    @Test public void middleRangeAndClampedEndMatchActualBytes() throws Exception {
        Reply middle = exchange("GET", "/video.mp4", "Range: bytes=1023-4098\r\n", null, true);
        assertEquals(206, middle.status);
        assertArrayEquals(Arrays.copyOfRange(video, 1023, 4099), middle.body);
        assertEquals("bytes 1023-4098/" + video.length, middle.headers.get("content-range"));
        Reply tail = exchange("GET", "/video.mp4", "Range: bytes=" + (video.length - 3) + "-999999999\r\n", null, true);
        assertArrayEquals(Arrays.copyOfRange(video, video.length - 3, video.length), tail.body);
    }

    @Test public void suffixAndOpenEndedRangesWork() throws Exception {
        for (String range : Arrays.asList("bytes=-13", "bytes=" + (video.length - 13) + "-")) {
            Reply reply = exchange("GET", "/video.mp4", "Range: " + range + "\r\n", null, true);
            assertEquals(206, reply.status);
            assertArrayEquals(Arrays.copyOfRange(video, video.length - 13, video.length), reply.body);
        }
    }

    @Test public void invalidRangesReturn416WithActualSize() throws Exception {
        for (String range : Arrays.asList("bytes=99999999-", "bytes=5-2", "bytes=-0", "bytes=a-b",
                "bytes=0-99999999999999999999999999999999999999", "bytes=+2-3")) {
            Reply reply = exchange("GET", "/video.mp4", "Range: " + range + "\r\n", null, true);
            assertEquals(range, 416, reply.status);
            assertEquals("bytes */" + video.length, reply.headers.get("content-range"));
        }
        Reply empty = exchange("GET", "/empty.mp4", "Range: bytes=0-\r\n", null, true);
        assertEquals(416, empty.status);
        assertEquals("bytes */0", empty.headers.get("content-range"));
    }

    @Test public void multipleAndUnknownRangeUnitsFallBackToFullResponse() throws Exception {
        for (String range : Arrays.asList("bytes=0-1,4-5", "items=0-1")) {
            Reply reply = exchange("GET", "/video.mp4", "Range: " + range + "\r\n", null, true);
            assertEquals(200, reply.status);
            assertArrayEquals(video, reply.body);
        }
    }

    @Test public void rangeBeyondFourGigabytesUsesLongOffsets() throws Exception {
        File large = new File(directory, "large.mp4");
        long offset = 5L * 1024 * 1024 * 1024;
        try (RandomAccessFile file = new RandomAccessFile(large, "rw")) {
            file.seek(offset);
            file.write(new byte[]{12, 34, 56});
        }
        Reply reply = exchange("GET", "/large.mp4", "Range: bytes=" + offset + "-\r\n", null, true);
        assertEquals(206, reply.status);
        assertArrayEquals(new byte[]{12, 34, 56}, reply.body);
        assertEquals("bytes " + offset + "-" + (offset + 2) + "/" + (offset + 3), reply.headers.get("content-range"));
    }

    @Test public void propfindDepthZeroAndOneReturnValidNamespaceXml() throws Exception {
        Reply zero = exchange("PROPFIND", "/", "Depth: 0\r\n", null, true);
        assertEquals(207, zero.status);
        assertEquals(1, xml(zero).getElementsByTagNameNS("DAV:", "response").getLength());
        Reply one = exchange("PROPFIND", "/", "Depth: 1\r\n", null, true);
        Document document = xml(one);
        assertEquals(6, document.getElementsByTagNameNS("DAV:", "response").getLength());
        assertTrue(one.text().contains("%E4%B8%AD%E6%96%87%20%E7%A9%BA%E6%A0%BC%2B%26.mkv"));
        assertTrue(one.text().contains("&lt;script&gt;.txt"));
        assertEquals(2, document.getElementsByTagNameNS("DAV:", "collection").getLength());
    }

    @Test public void propfindRequestedPropertiesReturn404ForUnknownNamespaces() throws Exception {
        String body = "<d:propfind xmlns:d=\"DAV:\" xmlns:x=\"urn:test\"><d:prop>"
                + "<d:displayname/><d:getcontentlength/><x:missing/><withoutNamespace/>"
                + "</d:prop></d:propfind>";
        Reply reply = exchange("PROPFIND", "/video.mp4", "Depth: 0\r\n", body.getBytes(StandardCharsets.UTF_8), true);
        Document document = xml(reply);
        assertEquals(207, reply.status);
        assertEquals(2, document.getElementsByTagNameNS("DAV:", "propstat").getLength());
        assertTrue(reply.text().contains("HTTP/1.1 404 Not Found"));
        assertEquals(1, document.getElementsByTagNameNS("urn:test", "missing").getLength());
        assertEquals(1, document.getElementsByTagName("withoutNamespace").getLength());
    }

    @Test public void propnameAndAllpropIncludeWork() throws Exception {
        Reply names = exchange("PROPFIND", "/video.mp4", "Depth: 0\r\n",
                "<d:propfind xmlns:d=\"DAV:\"><d:propname/></d:propfind>".getBytes(StandardCharsets.UTF_8), true);
        assertEquals("", xml(names).getElementsByTagNameNS("DAV:", "displayname").item(0).getTextContent());
        Reply include = exchange("PROPFIND", "/", "Depth: 0\r\n",
                ("<d:propfind xmlns:d=\"DAV:\" xmlns:x=\"urn:test\"><d:allprop/>"
                        + "<d:include><x:extra/></d:include></d:propfind>").getBytes(StandardCharsets.UTF_8), true);
        assertEquals(1, xml(include).getElementsByTagNameNS("urn:test", "extra").getLength());
    }

    @Test public void infiniteDepthGetsExplicitFiniteDepthError() throws Exception {
        for (String header : Arrays.asList("", "Depth: infinity\r\n")) {
            Reply reply = exchange("PROPFIND", "/", header, null, true);
            assertEquals(403, reply.status);
            assertEquals(1, xml(reply).getElementsByTagNameNS("DAV:", "propfind-finite-depth").getLength());
        }
        assertEquals(400, exchange("PROPFIND", "/", "Depth: 9\r\n", null, true).status);
    }

    @Test public void rejectsMalformedXmlAndDtdIncludingUtf16() throws Exception {
        for (byte[] body : Arrays.asList(
                "<not-xml".getBytes(StandardCharsets.UTF_8),
                "<propfind/>".getBytes(StandardCharsets.UTF_8),
                "<!DOCTYPE x [<!ENTITY boom SYSTEM 'file:///etc/passwd'>]><d:propfind xmlns:d='DAV:'><d:allprop/></d:propfind>".getBytes(StandardCharsets.UTF_8),
                "<!DOCTYPE x><d:propfind xmlns:d='DAV:'><d:allprop/></d:propfind>".getBytes(StandardCharsets.UTF_16))) {
            assertEquals(400, exchange("PROPFIND", "/", "Depth: 0\r\n", body, true).status);
        }
    }

    @Test public void nestedAndUnicodePathsResolveWithoutTreatingPlusAsSpace() throws Exception {
        assertArrayEquals(new byte[]{1, 2, 3}, exchange("GET", "/%E4%B8%AD%E6%96%87%20%E7%A9%BA%E6%A0%BC+%26.mkv", "", null, true).body);
        assertArrayEquals(new byte[]{8, 9}, exchange("GET", "/%E7%94%B5%E5%BD%B1/nested.mp4", "", null, true).body);
        Reply folder = exchange("GET", "/%E7%94%B5%E5%BD%B1", "", null, true);
        assertTrue(folder.text().contains("/%E7%94%B5%E5%BD%B1/nested.mp4"));
    }

    @Test public void browserListingEscapesNamesAndRestrictsActiveContent() throws Exception {
        Reply reply = exchange("GET", "/", "", null, true);
        assertEquals(200, reply.status);
        assertFalse(reply.text().contains("<script>"));
        assertTrue(reply.text().contains("&lt;script&gt;"));
        assertTrue(reply.headers.get("content-security-policy").contains("frame-ancestors 'none'"));
    }

    @Test public void traversalAndAmbiguousPathsAreRejected() throws Exception {
        for (String path : Arrays.asList("/../x", "/%2e%2e/x", "/./x", "/%2Fetc", "/%5Cetc", "/%00x", "/%GG", "//host/x", "/x#fragment")) {
            assertEquals(path, 400, exchange("GET", path, "", null, true).status);
        }
        assertEquals(404, exchange("GET", "/missing.mp4", "", null, true).status);
    }

    @Test public void mutationMethodsNeverModifyTheSharedFiles() throws Exception {
        for (String method : Arrays.asList("PUT", "DELETE", "MOVE", "COPY", "MKCOL", "PROPPATCH", "LOCK", "UNLOCK", "POST")) {
            assertEquals(method, 405, exchange(method, "/video.mp4", "", null, true).status);
        }
        assertArrayEquals(video, Files.readAllBytes(new File(directory, "video.mp4").toPath()));
    }

    @Test public void validatorsAndIfRangeDoNotAcceptWeakEtagsForPartialContent() throws Exception {
        Reply full = exchange("HEAD", "/video.mp4", "", null, true);
        String etag = full.headers.get("etag");
        Reply unchanged = exchange("GET", "/video.mp4", "If-None-Match: " + etag + "\r\n", null, true);
        assertEquals(304, unchanged.status);
        assertEquals(0, unchanged.body.length);
        Reply weakRange = exchange("GET", "/video.mp4", "Range: bytes=0-2\r\nIf-Range: " + etag + "\r\n", null, true);
        assertEquals(200, weakRange.status);
        Reply datedRange = exchange("GET", "/video.mp4", "Range: bytes=0-2\r\nIf-Range: "
                + full.headers.get("last-modified") + "\r\n", null, true);
        assertEquals(206, datedRange.status);
        assertArrayEquals(Arrays.copyOfRange(video, 0, 3), datedRange.body);
    }

    @Test public void unknownSizeAndNonSeekableProviderStillStreamsWholeFile() throws Exception {
        store.unknown = true;
        Reply reply = exchange("GET", "/video.mp4", "Range: bytes=5-9\r\n", null, true);
        assertEquals(200, reply.status);
        assertEquals("none", reply.headers.get("accept-ranges"));
        assertFalse(reply.headers.containsKey("content-length"));
        assertArrayEquals(video, reply.body);
        Reply props = exchange("PROPFIND", "/video.mp4", "Depth: 0\r\n", null, true);
        assertTrue(props.text().contains("HTTP/1.1 404"));
    }

    @Test public void malformedAndOversizedRequestsAreBounded() throws Exception {
        assertEquals(400, raw("GET / HTTP/1.1\r\nContent-Length: -1\r\n\r\n").status);
        assertEquals(400, raw("GET / HTTP/1.1\r\nContent-Length: 1\r\nContent-Length: 1\r\n\r\n").status);
        assertEquals(413, raw("PROPFIND / HTTP/1.1\r\nContent-Length: 999999999\r\n\r\n").status);
        assertEquals(501, raw("PROPFIND / HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n").status);
        assertEquals(431, raw("GET / HTTP/1.1\r\nX-Fill: " + repeat('a', 33000) + "\r\n\r\n").status);
        assertEquals(417, exchange("GET", "/", "Expect: magic\r\n", null, true).status);
    }

    @Test public void expectContinueIsSentBeforeReadingAnAuthenticatedBody() throws Exception {
        try (Socket socket = socket()) {
            byte[] body = "<d:propfind xmlns:d='DAV:'><d:allprop/></d:propfind>".getBytes(StandardCharsets.UTF_8);
            socket.getOutputStream().write(("PROPFIND / HTTP/1.1\r\nAuthorization: " + AUTH
                    + "\r\nDepth: 0\r\nExpect: 100-continue\r\nContent-Length: " + body.length + "\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            byte[] interim = new byte[25];
            readFully(socket.getInputStream(), interim);
            assertEquals("HTTP/1.1 100 Continue\r\n\r\n", new String(interim, StandardCharsets.US_ASCII));
            socket.getOutputStream().write(body);
            assertEquals(207, readReply(socket.getInputStream()).status);
        }
    }

    @Test public void parallelRangeRequestsDoNotShareFilePositions() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(6);
        try {
            List<Future<Reply>> jobs = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                int offset = i * 1000;
                jobs.add(executor.submit(() -> exchange("GET", "/video.mp4",
                        "Range: bytes=" + offset + "-" + (offset + 999) + "\r\n", null, true)));
            }
            for (int i = 0; i < jobs.size(); i++) {
                Reply reply = jobs.get(i).get(5, TimeUnit.SECONDS);
                assertEquals(206, reply.status);
                assertArrayEquals(Arrays.copyOfRange(video, i * 1000, i * 1000 + 1000), reply.body);
            }
        } finally { executor.shutdownNow(); }
    }

    @Test public void stopClosesAnIncompleteClientConnectionAndReleasesThePort() throws Exception {
        try (Socket socket = socket()) {
            socket.getOutputStream().write("GET / HTTP/1.1\r\n".getBytes(StandardCharsets.US_ASCII));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (server.activeConnections() == 0 && System.nanoTime() < deadline) Thread.yield();
            assertTrue(server.activeConnections() > 0);
            int port = server.port();
            server.close();
            try {
                assertEquals(-1, socket.getInputStream().read());
            } catch (java.net.SocketException reset) {
                // Closing a socket with an unfinished incoming request can send RST.
                assertTrue(socket.isConnected());
            }
            try (java.net.ServerSocket probe = new java.net.ServerSocket()) {
                probe.setReuseAddress(true);
                probe.bind(new java.net.InetSocketAddress(InetAddress.getLoopbackAddress(), port));
            }
        }
    }

    @Test public void multipleMountsBrowseAndRangeReadIndependentDirectories() throws Exception {
        File second = temporary.newFolder("other");
        Files.write(new File(second, "video.mp4").toPath(), new byte[]{91, 92, 93, 94});
        server.close();
        server = new WebDavServer(new MultiShareStore(List.of(
                new MultiShareStore.Mount("one", "电影", store),
                new MultiShareStore.Mount("two", "电影 (2)", new FileStore(second)))),
                "webdav", "testpass123", null);
        server.start(InetAddress.getLoopbackAddress(), 0);
        Reply listing = exchange("PROPFIND", "/", "Depth: 1\r\n", null, true);
        assertEquals(3, xml(listing).getElementsByTagNameNS("DAV:", "collection").getLength());
        assertArrayEquals(video, exchange("GET", "/%E7%94%B5%E5%BD%B1/video.mp4", "", null, true).body);
        Reply range = exchange("GET", "/%E7%94%B5%E5%BD%B1%20%282%29/video.mp4", "Range: bytes=1-2\r\n", null, true);
        assertEquals(206, range.status); assertArrayEquals(new byte[]{92, 93}, range.body);
        assertEquals(404, exchange("GET", "/video.mp4", "", null, true).status);
    }
    @Test public void authenticatedPeerTelemetryCountsBodiesAndRejectsAnonymousPeers() throws Exception {
        server.close();
        java.util.concurrent.atomic.AtomicInteger active = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.atomic.AtomicLong sent = new java.util.concurrent.atomic.AtomicLong(), received = new java.util.concurrent.atomic.AtomicLong();
        java.util.concurrent.BlockingQueue<String> agents = new java.util.concurrent.LinkedBlockingQueue<>();
        java.util.concurrent.BlockingQueue<Boolean> done = new java.util.concurrent.LinkedBlockingQueue<>();
        server = new WebDavServer(store, "webdav", "testpass123", new WebDavServer.Listener() {
            @Override public void completed(String ip, String method, String path, int status, long bytes, boolean interrupted) {
                done.add(true);
            }
            @Override public void failed(String error) { fail(error); }
            @Override public void connected(String ip, String agent) { active.incrementAndGet(); agents.add(agent); }
            @Override public void transferred(String ip, String agent, long output, long input) { sent.addAndGet(output); received.addAndGet(input); }
            @Override public void disconnected(String ip, String agent) { active.decrementAndGet(); }
        });
        server.start(InetAddress.getLoopbackAddress(), 0);
        exchange("GET", "/", "User-Agent: Anonymous\r\n", null, false);
        assertNotNull(done.poll(2, TimeUnit.SECONDS)); assertNull(agents.poll()); assertEquals(0, sent.get());
        byte[] body = "<d:propfind xmlns:d='DAV:'><d:allprop/></d:propfind>".getBytes(StandardCharsets.UTF_8);
        Reply reply = exchange("PROPFIND", "/", "Depth: 0\r\nUser-Agent: Test Player\r\n", body, true);
        assertNotNull(done.poll(2, TimeUnit.SECONDS));
        assertEquals("Test Player", agents.poll());
        assertEquals(0, active.get()); assertEquals(reply.body.length, sent.get()); assertEquals(body.length, received.get());
    }

    @Test public void disabledDeviceCannotChangeAgentOrReadAnyMethodAndEnableRestoresIt() throws Exception {
        server.setClientEnabled("192.168.99.99", false);
        assertEquals(200, exchange("GET", "/video.mp4", "", null, true).status);
        String client = InetAddress.getLoopbackAddress().getHostAddress();
        server.setClientEnabled(client, false);
        for (String method : List.of("GET", "HEAD", "PROPFIND", "OPTIONS"))
            assertEquals(403, exchange(method, "/video.mp4", "User-Agent: Changed Agent\r\n", null, true).status);
        assertEquals(403, exchange("PROPFIND", "/", "Expect: 100-continue\r\nDepth: 0\r\n", null, true).status);
        assertEquals(401, exchange("GET", "/", "", null, false).status);
        server.setClientEnabled(client, true);
        assertEquals(200, exchange("GET", "/video.mp4", "", null, true).status);
        assertFalse(server.isClientEnabled("192.168.99.99"));
    }
    @Test public void disableClosesAnAdmittedConnectionBeforeItsBodyCompletes() throws Exception {
        server.close();
        java.util.concurrent.CountDownLatch admitted = new java.util.concurrent.CountDownLatch(1);
        server = new WebDavServer(store, "webdav", "testpass123", new WebDavServer.Listener() {
            @Override public void completed(String ip, String method, String path, int status, long bytes, boolean interrupted) {}
            @Override public void failed(String error) { fail(error); }
            @Override public void connected(String ip, String agent) { admitted.countDown(); }
        });
        server.start(InetAddress.getLoopbackAddress(), 0);
        try (Socket socket = socket()) {
            socket.getOutputStream().write(("PROPFIND / HTTP/1.1\r\nAuthorization: " + AUTH
                    + "\r\nDepth: 0\r\nContent-Length: 52\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            assertTrue(admitted.await(2, TimeUnit.SECONDS));
            server.setClientEnabled(InetAddress.getLoopbackAddress().getHostAddress(), false);
            try { assertEquals(-1, socket.getInputStream().read()); }
            catch (java.net.SocketException reset) { assertTrue(socket.isConnected()); }
        }
    }

    private Reply exchange(String method, String path, String extra, byte[] body, boolean auth) throws Exception {
        ByteArrayOutputStream request = new ByteArrayOutputStream();
        String headers = method + " " + path + " HTTP/1.1\r\nHost: localhost\r\n"
                + (auth ? "Authorization: " + AUTH + "\r\n" : "") + extra
                + (body == null ? "" : "Content-Length: " + body.length + "\r\n") + "\r\n";
        request.write(headers.getBytes(StandardCharsets.US_ASCII));
        if (body != null) request.write(body);
        try (Socket socket = socket()) {
            socket.getOutputStream().write(request.toByteArray());
            return readReply(socket.getInputStream());
        }
    }

    private Reply raw(String request) throws Exception {
        try (Socket socket = socket()) {
            socket.getOutputStream().write(request.getBytes(StandardCharsets.ISO_8859_1));
            return readReply(socket.getInputStream());
        }
    }
    private Socket socket() throws IOException {
        Socket socket = new Socket(InetAddress.getLoopbackAddress(), server.port());
        socket.setSoTimeout(5000);
        return socket;
    }
    private static Reply readReply(InputStream input) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int n;
        while ((n = input.read(buffer)) >= 0) bytes.write(buffer, 0, n);
        byte[] raw = bytes.toByteArray();
        String asText = new String(raw, StandardCharsets.ISO_8859_1);
        int split = asText.indexOf("\r\n\r\n");
        if (split < 0) throw new IOException("No HTTP response");
        String[] lines = asText.substring(0, split).split("\r\n");
        Map<String, String> headers = new LinkedHashMap<>();
        for (int i = 1; i < lines.length; i++) {
            int colon = lines[i].indexOf(':');
            headers.put(lines[i].substring(0, colon).toLowerCase(java.util.Locale.ROOT), lines[i].substring(colon + 1).trim());
        }
        return new Reply(Integer.parseInt(lines[0].split(" ")[1]), headers, Arrays.copyOfRange(raw, split + 4, raw.length));
    }
    private static void readFully(InputStream in, byte[] bytes) throws IOException {
        int offset = 0;
        while (offset < bytes.length) {
            int n = in.read(bytes, offset, bytes.length - offset);
            if (n < 0) throw new IOException("Unexpected EOF");
            offset += n;
        }
    }
    private static String repeat(char ch, int count) {
        char[] chars = new char[count];
        Arrays.fill(chars, ch);
        return new String(chars);
    }
    private static Document xml(Reply reply) throws Exception {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setNamespaceAware(true);
        return factory.newDocumentBuilder().parse(new ByteArrayInputStream(reply.body));
    }
    private static final class Reply {
        final int status;
        final Map<String, String> headers;
        final byte[] body;
        Reply(int status, Map<String, String> headers, byte[] body) { this.status = status; this.headers = headers; this.body = body; }
        String text() { return new String(body, StandardCharsets.UTF_8); }
    }
    private static final class FileStore implements ResourceStore {
        final File root;
        volatile boolean unknown;
        FileStore(File root) { this.root = root; }
        Node node(File file) {
            return new Node(file.getAbsolutePath(), file.getName(), file.isDirectory(), unknown ? -1 : file.length(),
                    file.lastModified(), file.getName().endsWith(".mp4") ? "video/mp4" : "application/octet-stream");
        }
        @Override public Node root() { return node(root); }
        @Override public Node child(Node parent, String name) {
            File child = new File(parent.id, name);
            return child.exists() ? node(child) : null;
        }
        @Override public List<Node> children(Node parent) {
            List<Node> nodes = new ArrayList<>();
            File[] files = new File(parent.id).listFiles();
            if (files != null) for (File file : files) nodes.add(node(file));
            return nodes;
        }
        @Override public ReadHandle open(Node node) throws IOException {
            RandomAccessFile file = new RandomAccessFile(node.id, "r");
            return new ReadHandle() {
                final InputStream stream = new InputStream() {
                    @Override public int read() throws IOException { return file.read(); }
                    @Override public int read(byte[] b, int off, int len) throws IOException { return file.read(b, off, len); }
                };
                @Override public InputStream stream() { return stream; }
                @Override public long size() { try { return unknown ? -1 : file.length(); } catch (IOException e) { return -1; } }
                @Override public boolean seekable() { return !unknown; }
                @Override public void seek(long offset) throws IOException { file.seek(offset); }
                @Override public void close() throws IOException { file.close(); }
            };
        }
    }
}
