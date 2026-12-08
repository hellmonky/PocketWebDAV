package dev.mobilewebdav.core;

import java.io.BufferedInputStream;
import java.io.Closeable;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** Bounded HTTP transport shared by the Android app and the real-socket tests. */
public final class WebDavServer implements Closeable {
    public interface Listener {
        void completed(String client, String method, String path, int status, long bytes, boolean interrupted);
        void failed(String message);
        default void connected(String client, String agent) {}
        default void transferred(String client, String agent, long sent, long received) {}
        default void disconnected(String client, String agent) {}
    }
    private final DavHandler handler;
    private final Listener listener;
    private final ServerSocket server = new ServerSocket();
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(0, 8, 30, TimeUnit.SECONDS,
            new SynchronousQueue<>(), r -> { Thread t = new Thread(r, "webdav-client"); t.setDaemon(true); return t; });
    private final ScheduledExecutorService watchdog = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "webdav-watchdog"); t.setDaemon(true); return t;
    });
    private final Set<Connection> connections = ConcurrentHashMap.newKeySet();
    private final Set<String> disabledClients = ConcurrentHashMap.newKeySet();
    private final Object accessLock = new Object();
    private final AtomicLong bytes = new AtomicLong(), requests = new AtomicLong();
    private volatile boolean closed;

    private static final class Connection {
        final Socket socket;
        final String client;
        volatile long touched = System.nanoTime();
        Connection(Socket socket) {
            this.socket = socket;
            client = socket.getInetAddress().getHostAddress();
        }
        void close() { try { socket.close(); } catch (IOException ignored) {} }
    }

    public WebDavServer(ResourceStore store, String username, String password, Listener listener) throws IOException {
        handler = new DavHandler(store, username, password);
        this.listener = listener;
    }

    /** A null address listens on all interfaces, including tethering interfaces. */
    public void start(InetAddress address, int port) throws IOException {
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(address, port), 16);
        watchdog.scheduleAtFixedRate(() -> {
            long now = System.nanoTime();
            for (Connection c : connections) {
                // Also interrupts blocked output writes; SO_TIMEOUT only covers reads.
                if (now - c.touched > TimeUnit.SECONDS.toNanos(60)) c.close();
            }
        }, 10, 10, TimeUnit.SECONDS);
        Thread accept = new Thread(this::accept, "webdav-accept");
        accept.setDaemon(true);
        accept.start();
    }

    public int port() { return server.getLocalPort(); }
    public int activeConnections() { return connections.size(); }
    public long bytesSent() { return bytes.get(); }
    public long requestCount() { return requests.get(); }

    /** Block by network identity, independent of the client's mutable User-Agent. */
    public void setClientEnabled(String client, boolean enabled) {
        synchronized (accessLock) {
            if (enabled) disabledClients.remove(client);
            else {
                disabledClients.add(client);
                for (Connection connection : connections)
                    if (connection.client.equals(client)) connection.close();
            }
        }
    }
    public boolean isClientEnabled(String client) { return !disabledClients.contains(client); }

    private void accept() {
        try {
            while (!closed) {
                Socket socket = server.accept();
                socket.setSoTimeout(15000);
                socket.setTcpNoDelay(true);
                Connection connection = new Connection(socket);
                connections.add(connection);
                try {
                    workers.execute(() -> serve(connection));
                } catch (RejectedExecutionException e) {
                    // Do not block the accept thread writing to an unresponsive ninth client.
                    connection.close();
                    connections.remove(connection);
                }
            }
        } catch (IOException e) {
            if (!closed && listener != null) listener.failed("Network listener stopped");
        }
    }

    private void serve(Connection c) {
        HttpRequest request = null;
        HttpResponse response = null;
        long[] sent = {0};
        boolean started = false, interrupted = false;
        boolean authenticated = false;
        String client = c.client, agent = "";
        int status = 500;
        try (Socket socket = c.socket) {
            BufferedInputStream in = new BufferedInputStream(socket.getInputStream(), 8192);
            try {
                request = HttpRequest.readHeaders(in);
                if (request == null) return;
                // Authenticate before reading a body or sending 100 Continue.
                if (!handler.authenticated(request)) response = handler.unauthorized();
                else {
                    agent = request.header("user-agent");
                    if (agent == null) agent = "未知客户端";
                    agent = agent.replaceAll("[\\p{Cntrl}]", "");
                    if (agent.length() > 120) agent = agent.substring(0, 120);
                    // Admission and disable use the same lock: a request cannot
                    // enter after disable has closed the existing connections.
                    synchronized (accessLock) {
                        if (!isClientEnabled(client)) response = HttpResponse.error(403, "Device disabled");
                        else {
                            authenticated = true;
                            if (listener != null) listener.connected(client, agent);
                        }
                    }
                    final String peerAgent = agent;
                    request.activity = () -> {
                        if (socket.isClosed()) throw new IOException("Transfer interrupted");
                        c.touched = System.nanoTime();
                    };
                    String expect = request.header("expect");
                    if (response != null) {
                        // A disabled device must not read a body or open a resource.
                    } else if (expect != null && !expect.equalsIgnoreCase("100-continue")) {
                        response = HttpResponse.error(417, "Unsupported expectation");
                    } else {
                        response = handler.preflight(request);
                        if (response == null && expect != null) {
                            socket.getOutputStream().write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                            socket.getOutputStream().flush();
                        }
                        if (response == null) {
                            socket.setSoTimeout(60000);
                            request.readBody(in, n -> {
                                c.touched = System.nanoTime();
                                if (listener != null) listener.transferred(client, peerAgent, 0, n);
                            });
                            response = handler.handle(request);
                        }
                    }
                }
            } catch (HttpRequest.Failure e) {
                response = HttpResponse.error(e.status, e.getMessage());
            } catch (SocketTimeoutException e) {
                response = HttpResponse.error(408, "Request timed out");
            } catch (RuntimeException e) {
                response = HttpResponse.error(500, "Unable to serve request");
            }
            status = response.status;
            c.touched = System.nanoTime();
            started = true;
            final boolean authorized = authenticated;
            final String peerAgent = agent;
            response.write(socket.getOutputStream(), request != null && request.method.equals("HEAD"), n -> {
                sent[0] += n;
                bytes.addAndGet(n);
                c.touched = System.nanoTime();
                if (authorized && listener != null) listener.transferred(client, peerAgent, n, 0);
            });
            // Send FIN after the response. Consume a small amount of pending request
            // data before close so rejected headers/bodies do not erase the response
            // with a TCP reset. This is bounded in both time and bytes.
            socket.shutdownOutput();
            socket.setSoTimeout(200);
            try {
                byte[] discard = new byte[4096];
                int remaining = HttpRequest.MAX_BODY;
                while (remaining > 0) {
                    int n = in.read(discard, 0, Math.min(remaining, discard.length));
                    if (n < 0) break;
                    remaining -= n;
                }
            } catch (IOException ignored) {}
        } catch (IOException e) {
            interrupted = true;
        } finally {
            if (response != null) try { response.close(); } catch (IOException ignored) {}
            connections.remove(c);
            if (authenticated && listener != null) listener.disconnected(client, agent);
            if (request != null || started) {
                requests.incrementAndGet();
                if (listener != null) {
                    String target = request == null ? "" : request.target;
                    int query = target.indexOf('?');
                    if (query >= 0) target = target.substring(0, query);
                    listener.completed(c.socket.getInetAddress().getHostAddress(),
                            request == null ? "HTTP" : request.method, target, status, sent[0], interrupted);
                }
            }
        }
    }

    @Override public void close() {
        closed = true;
        try { server.close(); } catch (IOException ignored) {}
        for (Connection c : connections) c.close();
        workers.shutdownNow();
        watchdog.shutdownNow();
    }
}
