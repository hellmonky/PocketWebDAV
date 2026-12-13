package dev.mobilewebdav.core;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

/**
 * Pins the two byte layouts that real clients depend on: the SMB2 NEGOTIATE response
 * and the position of the NTLM MIC. Both are easy to "fix" into a shape that a
 * permissive client library accepts while a real client refuses the connection.
 */
public class SmbWireFormatTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    @Test public void negotiateResponsePutsSecurityModeAndDialectAtSpecOffsets() throws Exception {
        ProtocolTestStore store = new ProtocolTestStore(temp.newFolder());
        try (SmbServer server = new SmbServer(store.mounted(), "viewer", "pass12345", null)) {
            server.start(InetAddress.getLoopbackAddress(), 0);
            try (Socket socket = new Socket("127.0.0.1", server.port())) {
                socket.setSoTimeout(5000);
                DataOutputStream out = new DataOutputStream(socket.getOutputStream());
                DataInputStream in = new DataInputStream(socket.getInputStream());
                ByteBuffer request = ByteBuffer.allocate(104).order(ByteOrder.LITTLE_ENDIAN);
                request.putInt(0x424d53fe).putShort((short) 64).putShort((short) 1).putInt(0)
                        .putShort((short) 0).putShort((short) 1).putInt(0).putInt(0).putLong(1)
                        .putInt(0).putInt(0).putLong(0).put(new byte[16])
                        .putShort((short) 36).putShort((short) 1).putShort((short) 1).putShort((short) 0)
                        .putInt(0).put(new byte[16]).putLong(0).putShort((short) 0x0210);
                out.writeInt(request.capacity()); out.write(request.array()); out.flush();
                byte[] reply = new byte[in.readInt()];
                in.readFully(reply);
                ByteBuffer body = ByteBuffer.wrap(reply).order(ByteOrder.LITTLE_ENDIAN);
                assertEquals("StructureSize", 65, body.getShort(64) & 0xffff);
                assertEquals("SecurityMode", 3, body.getShort(66) & 0xffff);
                assertEquals("DialectRevision", 0x0210, body.getShort(68) & 0xffff);
                assertEquals("NegotiateContextCount", 0, body.getShort(70) & 0xffff);
                int offset = body.getShort(64 + 56) & 0xffff, length = body.getShort(64 + 58) & 0xffff;
                assertEquals("security buffer must follow the 64-byte fixed part", 128, offset);
                assertEquals(reply.length - offset, length);
                assertEquals("NegTokenInit", 0x60, reply[offset] & 0xff);
            }
        }
    }

    @Test public void authMicIsAcceptedAtOffset64WithoutVersionAndAtOffset72WithIt() throws Exception {
        for (boolean version : new boolean[]{false, true}) {
            Ntlm ntlm = new Ntlm("viewer", "pass12345");
            byte[] negotiate = negotiate();
            byte[] challenge = Ntlm.token(ntlm.challenge(Ntlm.spnego(1, negotiate)));
            byte[] auth = authenticate(negotiate, challenge, version, null);
            byte[] key = ntlm.authenticate(Ntlm.spnego(3, auth));
            assertArrayEquals("session key is the key exchange key", sessionKeyOf(auth), key);
        }
    }

    @Test public void authWithAlteredMicIsRejected() throws Exception {
        Ntlm ntlm = new Ntlm("viewer", "pass12345");
        byte[] negotiate = negotiate();
        byte[] challenge = Ntlm.token(ntlm.challenge(Ntlm.spnego(1, negotiate)));
        byte[] auth = authenticate(negotiate, challenge, false, null);
        auth[64] ^= 1;
        try {
            ntlm.authenticate(Ntlm.spnego(3, auth));
            fail("an altered MIC must not authenticate");
        } catch (java.io.IOException expected) {
            // The session must stay unauthenticated.
        }
    }

    private static byte[] negotiate() {
        ByteBuffer message = ByteBuffer.allocate(40).order(ByteOrder.LITTLE_ENDIAN);
        message.put(new byte[]{'N','T','L','M','S','S','P',0}).putInt(1).putInt(0x00888215)
                .putShort((short) 0).putShort((short) 0).putShort((short) 0).putShort((short) 0)
                .put(new byte[8]);
        return message.array();
    }

    private static byte[] sessionKeyOf(byte[] auth) throws Exception {
        int ntLength = Short.toUnsignedInt(ByteBuffer.wrap(auth).order(ByteOrder.LITTLE_ENDIAN).getShort(20));
        int ntOffset = ByteBuffer.wrap(auth).order(ByteOrder.LITTLE_ENDIAN).getInt(24);
        byte[] proof = Arrays.copyOfRange(auth, ntOffset, ntOffset + 16);
        assertEquals(ntLength >= 48, true);
        return Ntlm.hmac("HmacMD5", responseKey("POCKET"), proof);
    }

    private static byte[] responseKey(String domain) throws Exception {
        return Ntlm.hmac("HmacMD5", Ntlm.md4(utf16("pass12345")), utf16("VIEWER" + domain));
    }

    private static byte[] authenticate(byte[] negotiate, byte[] challengeMessage, boolean version,
                                       byte[] micOverride) throws Exception {
        byte[] challenge = Arrays.copyOfRange(challengeMessage, 24, 32);
        byte[] key = responseKey("POCKET");
        byte[] clientChallenge = new byte[8];
        new java.security.SecureRandom().nextBytes(clientChallenge);
        ByteBuffer blob = ByteBuffer.allocate(40).order(ByteOrder.LITTLE_ENDIAN);
        blob.put(new byte[]{1, 1, 0, 0}).putInt(0).putLong(Ntlm.fileTime(System.currentTimeMillis()))
                .put(clientChallenge).putInt(0)
                .putShort((short) 2).putShort((short) 4).put(new byte[]{2, 0, 0, 0})
                .putShort((short) 0).putShort((short) 0);
        byte[] nt = Ntlm.concat(Ntlm.hmac("HmacMD5", key, Ntlm.concat(challenge, blob.array())), blob.array());
        byte[] sessionKey = Ntlm.hmac("HmacMD5", key, Arrays.copyOf(nt, 16));
        byte[] domain = utf16("POCKET"), user = utf16("viewer");
        int micOffset = version ? 72 : 64, at = micOffset + 16;
        byte[] message = new byte[at + nt.length + domain.length + user.length];
        ByteBuffer out = ByteBuffer.wrap(message).order(ByteOrder.LITTLE_ENDIAN);
        out.put(new byte[]{'N','T','L','M','S','S','P',0}).putInt(8, 3)
                .putInt(12, 0).putInt(60, 0x00888215 | (version ? 0x02000000 : 0));
        at = place(out, message, 20, nt, at);
        at = place(out, message, 28, domain, at);
        at = place(out, message, 36, user, at);
        place(out, message, 44, new byte[0], at);
        place(out, message, 52, new byte[0], at);
        byte[] mic = micOverride != null ? micOverride
                : Ntlm.hmac("HmacMD5", sessionKey, Ntlm.concat(negotiate, challengeMessage, message));
        System.arraycopy(mic, 0, message, micOffset, 16);
        return message;
    }

    private static int place(ByteBuffer out, byte[] message, int descriptor, byte[] value, int offset) {
        out.putShort(descriptor, (short) value.length).putShort(descriptor + 2, (short) value.length)
                .putInt(descriptor + 4, offset);
        System.arraycopy(value, 0, message, offset, value.length);
        return offset + value.length;
    }

    private static byte[] utf16(String value) { return value.getBytes(StandardCharsets.UTF_16LE); }
}
