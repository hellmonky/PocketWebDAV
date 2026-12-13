package dev.mobilewebdav.core;

import java.io.File;
import java.io.RandomAccessFile;
import java.net.InetAddress;
import java.nio.file.Files;

/** Fixture for tools/verify_nfs.py; exits when the verifier closes stdin. */
public final class NfsInteropHarness {
    public static void main(String[] args) throws Exception {
        ProtocolTestStore store = new ProtocolTestStore(new File(args[0]));
        byte[] video = new byte[512 * 1024 + 17];
        for (int i = 0; i < video.length; i++) video[i] = (byte) (i * 31 + 7);
        Files.write(new File(store.directory, "中文 空格+.mp4").toPath(), video);
        try (RandomAccessFile file = new RandomAccessFile(new File(store.directory, "large.mkv"), "rw")) {
            file.seek(5L * 1024 * 1024 * 1024); file.write(new byte[]{9,8,7,6,5});
        }
        try (NfsServer server = new NfsServer(store.mounted(), 0, 0, null)) {
            server.start(InetAddress.getLoopbackAddress(), 0);
            System.out.println(server.port() + " " + server.mountPort());
            System.out.flush();
            while (System.in.read() >= 0) { /* lifetime owned by the verifier */ }
        }
    }
}
