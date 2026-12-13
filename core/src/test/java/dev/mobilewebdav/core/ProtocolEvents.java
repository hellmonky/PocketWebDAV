package dev.mobilewebdav.core;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

final class ProtocolEvents implements ShareServer.Listener {
    final AtomicInteger active = new AtomicInteger(), reads = new AtomicInteger();
    final AtomicLong sent = new AtomicLong(), received = new AtomicLong();
    final CountDownLatch read = new CountDownLatch(1), logoff = new CountDownLatch(1);
    volatile String path;
    volatile boolean interrupted;
    @Override public void failed(String message) { throw new AssertionError(message); }
    @Override public void connected(String client, String agent) { active.incrementAndGet(); }
    @Override public void disconnected(String client, String agent) { active.decrementAndGet(); }
    @Override public void transferred(String client, String agent, long sent, long received) {
        this.sent.addAndGet(sent); this.received.addAndGet(received);
    }
    @Override public void completed(String client, String method, String path, int status, long bytes, boolean interrupted) {
        if (method.equals("READ")) {
            this.path = path; this.interrupted = interrupted; reads.incrementAndGet(); read.countDown();
        }
        if (method.equals("LOGOFF")) logoff.countDown();
    }
}
