package dev.mobilewebdav.core;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/** Bounded RFC 4506 codec; malformed lengths never allocate from untrusted values. */
final class Xdr {
    static final class Malformed extends IOException {
        Malformed(String message) { super(message); }
    }
    final ByteBuffer input;
    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    private final DataOutputStream output = new DataOutputStream(bytes);
    Xdr() { input = null; }
    Xdr(byte[] data) { input = ByteBuffer.wrap(data).order(ByteOrder.BIG_ENDIAN); }
    int integer() throws IOException { require(4); return input.getInt(); }
    long unsigned() throws IOException { return Integer.toUnsignedLong(integer()); }
    long hyper() throws IOException { require(8); return input.getLong(); }
    void require(int length) throws IOException {
        if (length < 0 || input.remaining() < length) throw new Malformed("Truncated XDR");
    }
    byte[] opaque(int limit) throws IOException {
        long length = unsigned();
        if (length > limit) throw new Malformed("Oversized XDR");
        int n = (int) length, padded = (n + 3) & ~3;
        require(padded);
        byte[] result = new byte[n]; input.get(result); input.position(input.position() + padded - n);
        return result;
    }
    byte[] fixed(int length) throws IOException {
        require(length); byte[] result = new byte[length]; input.get(result); return result;
    }
    String string(int limit) throws IOException {
        try {
            return StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(opaque(limit))).toString();
        } catch (CharacterCodingException e) { throw new Malformed("Invalid UTF-8"); }
    }
    Xdr integer(int value) throws IOException { output.writeInt(value); return this; }
    Xdr hyper(long value) throws IOException { output.writeLong(value); return this; }
    Xdr bool(boolean value) throws IOException { return integer(value ? 1 : 0); }
    Xdr raw(byte[] data) throws IOException { output.write(data); return this; }
    Xdr opaque(byte[] data) throws IOException {
        integer(data.length); raw(data);
        for (int i = data.length; (i & 3) != 0; i++) output.writeByte(0);
        return this;
    }
    Xdr string(String value) throws IOException { return opaque(value.getBytes(StandardCharsets.UTF_8)); }
    byte[] bytes() { return bytes.toByteArray(); }
    int size() { return bytes.size(); }
}
