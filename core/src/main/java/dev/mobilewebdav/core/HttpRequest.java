package dev.mobilewebdav.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.function.LongConsumer;

final class HttpRequest {
    static final int MAX_HEADERS = 32 * 1024, MAX_BODY = 64 * 1024;
    final String method, target;
    final Map<String, String> headers;
    byte[] body = new byte[0];
    InputStream bodyStream;
    interface Activity { void touch() throws IOException; }
    Activity activity = () -> {};

    static final class Failure extends IOException {
        final int status;
        Failure(int status, String message) { super(message); this.status = status; }
    }

    private HttpRequest(String method, String target, Map<String, String> headers) {
        this.method = method;
        this.target = target;
        this.headers = headers;
    }

    String header(String name) { return headers.get(name.toLowerCase(Locale.ROOT)); }

    static HttpRequest readHeaders(InputStream in) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        int tail = 0;
        while (true) {
            int c = in.read();
            if (c < 0) {
                if (bytes.size() == 0) return null;
                throw new Failure(400, "Incomplete request");
            }
            bytes.write(c);
            tail = (tail << 8) | c;
            if (tail == 0x0D0A0D0A) break;
            if (bytes.size() >= MAX_HEADERS) throw new Failure(431, "Headers too large");
        }
        String[] lines = new String(bytes.toByteArray(), StandardCharsets.ISO_8859_1).split("\r\n");
        String[] first = lines[0].split(" ", -1);
        if (first.length != 3 || !first[0].matches("[A-Z]+")
                || !(first[2].equals("HTTP/1.1") || first[2].equals("HTTP/1.0"))) {
            throw new Failure(400, "Malformed request line");
        }
        Map<String, String> headers = new LinkedHashMap<>();
        for (int i = 1; i < lines.length; i++) {
            int colon = lines[i].indexOf(':');
            if (colon < 1 || !lines[i].substring(0, colon).matches("[!#$%&'*+.^_`|~0-9A-Za-z-]+")) {
                throw new Failure(400, "Malformed header");
            }
            String key = lines[i].substring(0, colon).toLowerCase(Locale.ROOT);
            String value = lines[i].substring(colon + 1).trim();
            if (value.chars().anyMatch(c -> (c < 32 && c != 9) || c == 127)) {
                throw new Failure(400, "Invalid header value");
            }
            if (headers.put(key, value) != null) throw new Failure(400, "Duplicate header");
        }
        String transfer = headers.get("transfer-encoding");
        if (transfer != null && headers.containsKey("content-length")) throw new Failure(400, "Ambiguous body framing");
        if (transfer != null && (!first[0].equals("PUT") || !transfer.equalsIgnoreCase("chunked")))
            throw new Failure(501, "Transfer encoding unsupported");
        HttpRequest request = new HttpRequest(first[0], first[1], headers);
        request.bodyLength(); // Validate before sending 100 Continue.
        return request;
    }

    long bodyLength() throws Failure {
        try {
            String value = header("content-length");
            if (value == null) return 0;
            if (!value.matches("[0-9]+")) throw new NumberFormatException();
            long length = Long.parseLong(value);
            if (!method.equals("PUT") && length > MAX_BODY) throw new Failure(413, "Request body too large");
            return length;
        } catch (NumberFormatException e) {
            throw new Failure(400, "Invalid Content-Length");
        }
    }

    void readBody(InputStream in, LongConsumer received) throws IOException {
        if (method.equals("PUT")) {
            if (header("transfer-encoding") != null) bodyStream = new ChunkedBody(in, received);
            else {
                if (header("content-length") == null) throw new Failure(411, "Content-Length or chunked encoding required");
                bodyStream = new FixedBody(in, bodyLength(), received);
            }
            return;
        }
        body = new byte[(int) bodyLength()];
        int offset = 0;
        while (offset < body.length) {
            int n = in.read(body, offset, body.length - offset);
            if (n < 0) throw new Failure(400, "Incomplete request body");
            offset += n;
            received.accept(n);
        }
    }
    private static class FixedBody extends InputStream {
        final InputStream input;
        final LongConsumer progress;
        long remaining;
        FixedBody(InputStream input, long remaining, LongConsumer progress) {
            this.input = input; this.remaining = remaining; this.progress = progress;
        }
        @Override public int read() throws IOException {
            byte[] single = new byte[1];
            return read(single, 0, 1) < 0 ? -1 : single[0] & 255;
        }
        @Override public int read(byte[] bytes, int offset, int length) throws IOException {
            if (length == 0) return 0;
            if (remaining == 0) return -1;
            int count = input.read(bytes, offset, (int) Math.min(length, remaining));
            if (count < 0) throw new Failure(400, "Incomplete request body");
            remaining -= count;
            if (count > 0) progress.accept(count);
            return count;
        }
    }
    private static final class ChunkedBody extends FixedBody {
        private boolean ending, finished;
        ChunkedBody(InputStream input, LongConsumer progress) { super(input, 0, progress); }
        @Override public int read(byte[] bytes, int offset, int length) throws IOException {
            if (length == 0) return 0;
            if (finished) return -1;
            if (remaining == 0) {
                if (ending && (!line(input).isEmpty())) throw new Failure(400, "Invalid chunk ending");
                String size = line(input).split(";", 2)[0];
                try {
                    if (!size.matches("[0-9a-fA-F]+")) throw new NumberFormatException();
                    remaining = Long.parseLong(size, 16);
                } catch (NumberFormatException e) { throw new Failure(400, "Invalid chunk size"); }
                if (remaining == 0) {
                    int total = 0;
                    String trailer;
                    while (!(trailer = line(input)).isEmpty()) {
                        total += trailer.length() + 2;
                        if (total > MAX_HEADERS) throw new Failure(431, "Trailers too large");
                        if (trailer.indexOf(':') < 1) throw new Failure(400, "Invalid trailer");
                    }
                    finished = true;
                    return -1;
                }
                ending = true;
            }
            return super.read(bytes, offset, length);
        }
        private static String line(InputStream input) throws IOException {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            while (bytes.size() < MAX_HEADERS) {
                int value = input.read();
                if (value < 0) throw new Failure(400, "Incomplete chunked body");
                if (value == '\r') {
                    if (input.read() != '\n') throw new Failure(400, "Invalid chunk line");
                    return bytes.toString(StandardCharsets.US_ASCII.name());
                }
                if (value < 32 || value > 126) throw new Failure(400, "Invalid chunk line");
                bytes.write(value);
            }
            throw new Failure(431, "Chunk line too large");
        }
    }
}
