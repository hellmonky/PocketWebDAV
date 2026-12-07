package dev.mobilewebdav.core;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

final class HttpRequest {
    static final int MAX_HEADERS = 32 * 1024, MAX_BODY = 64 * 1024;
    final String method, target;
    final Map<String, String> headers;
    byte[] body = new byte[0];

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
        if (headers.containsKey("transfer-encoding")) throw new Failure(501, "Chunked requests unsupported");
        HttpRequest request = new HttpRequest(first[0], first[1], headers);
        request.bodyLength(); // Validate before sending 100 Continue.
        return request;
    }

    int bodyLength() throws Failure {
        try {
            String value = header("content-length");
            if (value == null) return 0;
            if (!value.matches("[0-9]+")) throw new NumberFormatException();
            long length = Long.parseLong(value);
            if (length > MAX_BODY) throw new Failure(413, "Request body too large");
            return (int) length;
        } catch (NumberFormatException e) {
            throw new Failure(400, "Invalid Content-Length");
        }
    }

    void readBody(InputStream in, java.util.function.LongConsumer received) throws IOException {
        body = new byte[bodyLength()];
        int offset = 0;
        while (offset < body.length) {
            int n = in.read(body, offset, body.length - offset);
            if (n < 0) throw new Failure(400, "Incomplete request body");
            offset += n;
            received.accept(n);
        }
    }
}
