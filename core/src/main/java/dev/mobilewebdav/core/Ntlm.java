package dev.mobilewebdav.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Locale;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** NTLMv2 only. A fresh challenge belongs to one connection and one authentication exchange. */
final class Ntlm {
    private static final byte[] SIGNATURE = {'N','T','L','M','S','S','P',0};
    private static final byte[] OID = {0x2b,6,1,4,1,(byte) 0x82,0x37,2,2,10};
    private final String username, password;
    private byte[] negotiate, challengeMessage, challenge;
    Ntlm(String username, String password) { this.username = username; this.password = password; }
    static byte[] token(byte[] security) throws IOException {
        if (signature(security, 0, security.length)) return security.clone();
        byte[] token = findToken(security, 0, security.length, 0);
        if (token != null) return token;
        throw new IOException("NTLM token required");
    }
    private static boolean signature(byte[] data, int at, int end) {
        if (end - at < 12) return false;
        for (int i = 0; i < 8; i++) if (data[at + i] != SIGNATURE[i]) return false;
        return true;
    }
    private static byte[] findToken(byte[] data, int at, int end, int depth) throws IOException {
        if (depth > 8) throw new IOException("SPNEGO is too deeply nested");
        while (at < end) {
            if (end - at < 2) throw new IOException("Truncated SPNEGO");
            int tag = data[at++] & 255, length = data[at++] & 255;
            if ((length & 128) != 0) {
                int count = length & 127;
                if (count < 1 || count > 2 || end - at < count) throw new IOException("Invalid SPNEGO length");
                length = 0; for (int i = 0; i < count; i++) length = (length << 8) | (data[at++] & 255);
            }
            if (length > end - at) throw new IOException("Truncated SPNEGO value");
            if (tag == 4 && signature(data, at, at + length)) return Arrays.copyOfRange(data, at, at + length);
            if ((tag & 32) != 0) {
                byte[] token = findToken(data, at, at + length, depth + 1);
                if (token != null) return token;
            }
            at += length;
        }
        return null;
    }
    byte[] challenge(byte[] security) throws IOException {
        negotiate = token(security);
        if (negotiate.length < 16 || number(negotiate, 8) != 1) throw new IOException("Invalid NTLM negotiate");
        challenge = new byte[8]; new SecureRandom().nextBytes(challenge);
        byte[] target = unicode("POCKET");
        ByteArrayOutputStream av = new ByteArrayOutputStream();
        av(av, 1, unicode("POCKET")); av(av, 2, target);
        av(av, 3, unicode("pocketwebdav")); av(av, 4, unicode("POCKET"));
        av(av, 7, ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(fileTime(System.currentTimeMillis())).array());
        av(av, 6, new byte[]{2,0,0,0}); // Require a MIC binding the three NTLM messages.
        av(av, 0, new byte[0]);
        byte[] info = av.toByteArray();
        int requested = number(negotiate, 12);
        int flags = 0x00888215 | (requested & 0xe0000000);
        challengeMessage = new byte[48 + target.length + info.length];
        ByteBuffer out = ByteBuffer.wrap(challengeMessage).order(ByteOrder.LITTLE_ENDIAN);
        out.put(SIGNATURE).putInt(2);
        buffer(out, target.length, 48); out.putInt(flags).put(challenge).putLong(0);
        buffer(out, info.length, 48 + target.length); out.put(target).put(info);
        return spnego(1, challengeMessage);
    }
    byte[] authenticate(byte[] security) throws IOException {
        if (challenge == null) throw new IOException("Missing NTLM challenge");
        byte[] auth = token(security);
        // Consume the challenge even when authentication fails.
        byte[] nonce = challenge; challenge = null;
        if (auth.length < 64 || number(auth, 8) != 3) throw new IOException("Invalid NTLM authenticate");
        byte[] nt = field(auth, 20), domain = field(auth, 28), user = field(auth, 36), encryptedKey = field(auth, 52);
        String login = new String(user, StandardCharsets.UTF_16LE);
        if (!username.equalsIgnoreCase(login) || nt.length < 48 || nt.length > 8192
                || nt[16] != 1 || nt[17] != 1 || nt[18] != 0 || nt[19] != 0)
            throw new IOException("Authentication failed");
        byte[] secret = hmac("HmacMD5", md4(unicode(password)),
                unicode(username.toUpperCase(Locale.ROOT) + new String(domain, StandardCharsets.UTF_16LE)));
        byte[] blob = Arrays.copyOfRange(nt, 16, nt.length);
        byte[] expected = hmac("HmacMD5", secret, concat(nonce, blob));
        if (!MessageDigest.isEqual(expected, Arrays.copyOf(nt, 16))) throw new IOException("Authentication failed");
        byte[] baseKey = hmac("HmacMD5", secret, expected);
        byte[] sessionKey = baseKey;
        int flags = number(auth, 60);
        if ((flags & 0x40000000) != 0) {
            if (encryptedKey.length != 16) throw new IOException("Invalid session key");
            try {
                Cipher rc4 = Cipher.getInstance("RC4");
                rc4.init(Cipher.DECRYPT_MODE, new SecretKeySpec(baseKey, "RC4"));
                sessionKey = rc4.doFinal(encryptedKey);
            } catch (GeneralSecurityException e) { throw new IOException("Session key unavailable", e); }
        }
        // The MIC occupies the sixteen bytes before the first payload field. Clients disagree
        // about the preceding eight-byte Version field even when it is not negotiated: smbj
        // sends it (MIC at 72), the macOS client does not (MIC at 64). Derive the position
        // from the payload rather than from NTLMSSP_NEGOTIATE_VERSION.
        int payload = auth.length;
        for (int offset : new int[]{12,20,28,36,44,52}) {
            if (Short.toUnsignedInt(ByteBuffer.wrap(auth).order(ByteOrder.LITTLE_ENDIAN).getShort(offset)) == 0) continue;
            int start = number(auth, offset + 4);
            if (start < 0 || start > auth.length) throw new IOException("Invalid NTLM field");
            payload = Math.min(payload, start);
        }
        int micOffset = payload - 16;
        if ((micOffset != 64 && micOffset != 72) || payload > auth.length) throw new IOException("Missing NTLM MIC");
        byte[] supplied = Arrays.copyOfRange(auth, micOffset, micOffset + 16);
        Arrays.fill(auth, micOffset, micOffset + 16, (byte) 0);
        byte[] mic = hmac("HmacMD5", sessionKey, concat(negotiate, challengeMessage, auth));
        if (!MessageDigest.isEqual(supplied, mic)) throw new IOException("Invalid NTLM MIC");
        return sessionKey;
    }
    static long fileTime(long millis) { return (Math.max(0, millis) + 11644473600000L) * 10000L; }
    private static int number(byte[] bytes, int offset) throws IOException {
        if (offset < 0 || offset > bytes.length - 4) throw new IOException("Truncated NTLM");
        return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getInt(offset);
    }
    private static byte[] field(byte[] bytes, int at) throws IOException {
        if (at > bytes.length - 8) throw new IOException("Truncated NTLM field");
        int length = Short.toUnsignedInt(ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getShort(at));
        int offset = number(bytes, at + 4);
        if (offset < 0 || offset > bytes.length - length) throw new IOException("Invalid NTLM field");
        return Arrays.copyOfRange(bytes, offset, offset + length);
    }
    private static void buffer(ByteBuffer out, int length, int offset) {
        out.putShort((short) length).putShort((short) length).putInt(offset);
    }
    private static byte[] unicode(String value) { return value.getBytes(StandardCharsets.UTF_16LE); }
    private static void av(ByteArrayOutputStream out, int id, byte[] value) {
        out.write(id); out.write(id >> 8); out.write(value.length); out.write(value.length >> 8);
        out.write(value, 0, value.length);
    }
    static byte[] hmac(String algorithm, byte[] key, byte[] data) throws IOException {
        try {
            Mac mac = Mac.getInstance(algorithm); mac.init(new SecretKeySpec(key, algorithm)); return mac.doFinal(data);
        } catch (GeneralSecurityException e) { throw new IOException("Authentication primitive unavailable", e); }
    }
    static byte[] concat(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) out.write(part, 0, part.length);
        return out.toByteArray();
    }
    static byte[] spnego(int state, byte[] token) {
        byte[] stateField = der(0xa0, der(0x0a, new byte[]{(byte) state}));
        byte[] fields = token == null ? stateField : concat(stateField, der(0xa1, der(6, OID)), der(0xa2, der(4, token)));
        return der(0xa1, der(0x30, fields));
    }
    static byte[] mechanisms() {
        byte[] spnegoOid = {0x2b,6,1,5,5,2};
        return der(0x60, concat(der(6, spnegoOid), der(0xa0, der(0x30, der(0xa0, der(0x30, der(6, OID)))))));
    }
    private static byte[] der(int tag, byte[] value) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(); out.write(tag);
        if (value.length < 128) out.write(value.length);
        else if (value.length < 256) { out.write(0x81); out.write(value.length); }
        else { out.write(0x82); out.write(value.length >> 8); out.write(value.length); }
        out.write(value, 0, value.length); return out.toByteArray();
    }

    /** RFC 1320 MD4 is used only for the NT password hash; it is not a general integrity hash. */
    static byte[] md4(byte[] input) {
        int length = ((input.length + 8) / 64 + 1) * 64;
        byte[] padded = Arrays.copyOf(input, length); padded[input.length] = (byte) 0x80;
        ByteBuffer data = ByteBuffer.wrap(padded).order(ByteOrder.LITTLE_ENDIAN);
        data.putLong(length - 8, input.length * 8L);
        int[] state = {0x67452301, 0xefcdab89, 0x98badcfe, 0x10325476};
        int[] x = new int[16];
        for (int block = 0; block < length; block += 64) {
            for (int i = 0; i < 16; i++) x[i] = data.getInt(block + i * 4);
            int[] v = state.clone();
            for (int round = 0; round < 3; round++) {
                int[] shifts = round == 0 ? new int[]{3,7,11,19} : round == 1 ? new int[]{3,5,9,13} : new int[]{3,9,11,15};
                for (int i = 0; i < 16; i++) {
                    int a = (4 - i % 4) % 4, b = (a + 1) % 4, c = (a + 2) % 4, d = (a + 3) % 4;
                    int f = round == 0 ? (v[b] & v[c]) | (~v[b] & v[d])
                            : round == 1 ? (v[b] & v[c]) | (v[b] & v[d]) | (v[c] & v[d]) : v[b] ^ v[c] ^ v[d];
                    int k = round == 0 ? i : round == 1 ? i % 4 * 4 + i / 4
                            : new int[]{0,8,4,12,2,10,6,14,1,9,5,13,3,11,7,15}[i];
                    v[a] = Integer.rotateLeft(v[a] + f + x[k] + (round == 0 ? 0 : round == 1 ? 0x5a827999 : 0x6ed9eba1), shifts[i % 4]);
                }
            }
            for (int i = 0; i < 4; i++) state[i] += v[i];
        }
        ByteBuffer result = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN);
        for (int word : state) result.putInt(word);
        return result.array();
    }
}
