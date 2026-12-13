package dev.mobilewebdav.core;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Bounded persistent TCP connections; controls are applied before each operation. */
abstract class ReadOnlyTcpServer implements ShareServer {
    final ReadOnlyFiles files;
    final Listener listener;
    private final Set<ServerSocket> sockets = ConcurrentHashMap.newKeySet();
    private final Set<Peer> peers = ConcurrentHashMap.newKeySet();
    private final Set<String> disabled = ConcurrentHashMap.newKeySet();
    private final Object access = new Object();
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(0, 8, 30, TimeUnit.SECONDS,
            new SynchronousQueue<>(), r -> { Thread t = new Thread(r, "share-client"); t.setDaemon(true); return t; });
    private final ScheduledExecutorService watchdog = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "share-watchdog"); t.setDaemon(true); return t;
    });
    private volatile boolean closed;
    private int primaryPort;
    private final java.util.concurrent.atomic.AtomicLong requests = new java.util.concurrent.atomic.AtomicLong();
    private boolean started;

    ReadOnlyTcpServer(ResourceStore store, Listener listener) {
        files = new ReadOnlyFiles(store); this.listener = listener;
    }
    final class Peer {
        final Socket socket;
        final String ip;
        volatile long touched = System.nanoTime();
        Peer(Socket socket) { this.socket = socket; ip = socket.getInetAddress().getHostAddress(); }
        void close() { try { socket.close(); } catch (IOException ignored) {} }
        void touch() throws IOException {
            if (socket.isClosed() || !isClientEnabled(ip)) throw new IOException("Connection closed");
            touched = System.nanoTime();
        }
        boolean begin(String agent) throws IOException {
            synchronized (access) {
                touch();
                requests.incrementAndGet();
                if (listener != null) listener.connected(ip, agent);
                return true;
            }
        }
        void end(String agent, String method, String path, int status, long bytes, boolean interrupted) {
            if (listener != null) {
                listener.disconnected(ip, agent);
                listener.completed(ip, method, path, status, bytes, interrupted);
            }
        }
        void sent(String agent, long bytes) {
            touched = System.nanoTime();
            if (listener != null) listener.transferred(ip, agent, bytes, 0);
        }
        void received(String agent, long bytes) {
            touched = System.nanoTime();
            if (listener != null) listener.transferred(ip, agent, 0, bytes);
        }
    }
    @Override public void start(InetAddress address, int port) throws IOException {
        synchronized (access) {
            if (closed || started) throw new IOException("Server already started or stopped");
            started = true;
            try {
                primaryPort = listen(address, port);
                watchdog.scheduleAtFixedRate(() -> {
                    long now = System.nanoTime();
                    for (Peer peer : peers)
                        if (now - peer.touched > TimeUnit.SECONDS.toNanos(60)) peer.close();
                }, 10, 10, TimeUnit.SECONDS);
            } catch (IOException | RuntimeException e) { close(); throw e; }
        }
    }
    final int listen(InetAddress address, int port) throws IOException {
        ServerSocket socket = new ServerSocket();
        try {
            synchronized (access) {
                if (closed) throw new IOException("Server stopped");
                socket.setReuseAddress(true);
                socket.bind(new InetSocketAddress(address, port), 16);
                sockets.add(socket);
            }
        } catch (IOException | RuntimeException e) { socket.close(); throw e; }
        Thread accept = new Thread(() -> {
            try {
                while (!closed) {
                    Socket client = socket.accept();
                    client.setTcpNoDelay(true);
                    client.setSoTimeout(60000);
                    Peer peer = new Peer(client);
                    synchronized (access) {
                        if (closed || disabled.contains(peer.ip)) { peer.close(); continue; }
                        peers.add(peer);
                    }
                    try {
                        workers.execute(() -> {
                            try (Socket ignored = client) { serve(peer, socket.getLocalPort()); }
                            catch (IOException | RuntimeException ignored) {}
                            finally { peers.remove(peer); }
                        });
                    } catch (java.util.concurrent.RejectedExecutionException e) {
                        peer.close(); peers.remove(peer);
                    }
                }
            } catch (IOException e) {
                if (!closed && listener != null) listener.failed("Network listener stopped");
            }
        }, "share-accept");
        accept.setDaemon(true); accept.start();
        return socket.getLocalPort();
    }
    abstract void serve(Peer peer, int localPort) throws IOException;
    @Override public int port() { return primaryPort; }
    @Override public long requestCount() { return requests.get(); }
    @Override public boolean isClientEnabled(String client) { return !disabled.contains(client); }
    @Override public void setClientEnabled(String client, boolean enabled) {
        synchronized (access) {
            if (enabled) disabled.remove(client);
            else { disabled.add(client); for (Peer peer : peers) if (peer.ip.equals(client)) peer.close(); }
        }
    }
    @Override public void close() {
        synchronized (access) {
            closed = true;
            for (ServerSocket socket : sockets) try { socket.close(); } catch (IOException ignored) {}
            for (Peer peer : peers) peer.close();
        }
        workers.shutdownNow(); watchdog.shutdownNow();
    }
}
