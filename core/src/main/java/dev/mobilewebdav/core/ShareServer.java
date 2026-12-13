package dev.mobilewebdav.core;

import java.io.Closeable;
import java.io.IOException;
import java.net.InetAddress;

/** Lifecycle and access controls shared by all file-sharing protocols. */
public interface ShareServer extends Closeable {
    interface Listener {
        void completed(String client, String method, String path, int status, long bytes, boolean interrupted);
        void failed(String message);
        default void connected(String client, String agent) {}
        default void transferred(String client, String agent, long sent, long received) {}
        default void disconnected(String client, String agent) {}
    }
    void start(InetAddress address, int port) throws IOException;
    int port();
    long requestCount();
    void setClientEnabled(String client, boolean enabled);
    boolean isClientEnabled(String client);
    @Override void close();
}
