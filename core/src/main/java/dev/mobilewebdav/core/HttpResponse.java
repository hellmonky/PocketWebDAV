package dev.mobilewebdav.core;

import java.io.ByteArrayInputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.function.LongConsumer;

final class HttpResponse implements Closeable {
    static final String READ_METHODS = "OPTIONS, PROPFIND, GET, HEAD";
    final int status;
    final Map<String, String> headers = new LinkedHashMap<>();
    InputStream body;
    Closeable owner;
    long length;

    HttpResponse(int status, String mime, InputStream body, long length, Closeable owner) {
        this.status = status;
        this.body = body;
        this.length = length;
        this.owner = owner;
        headers.put("Content-Type", mime);
        headers.put("DAV", "1");
        headers.put("Allow", READ_METHODS);
        headers.put("Connection", "close");
        headers.put("X-Content-Type-Options", "nosniff");
        headers.put("Cache-Control", "private, no-cache");
    }

    static HttpResponse text(int status, String mime, String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        return new HttpResponse(status, mime, new ByteArrayInputStream(bytes), bytes.length, null);
    }

    static HttpResponse error(int status, String text) {
        return text(status, "text/plain; charset=utf-8", text + "\n");
    }

    HttpResponse header(String key, String value) { headers.put(key, value); return this; }

    void write(OutputStream out, boolean head, LongConsumer progress) throws IOException {
        headers.put("Date", date(System.currentTimeMillis()));
        if (length >= 0 && status != 304) headers.put("Content-Length", Long.toString(length));
        StringBuilder b = new StringBuilder("HTTP/1.1 " + status + " " + reason(status) + "\r\n");
        for (Map.Entry<String, String> header : headers.entrySet()) {
            // Metadata supplied by document providers must never inject HTTP headers.
            b.append(header.getKey()).append(": ").append(header.getValue()
                    .replace("\r", "").replace("\n", "")).append("\r\n");
        }
        out.write(b.append("\r\n").toString().getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
        if (!head && status != 304 && body != null) {
            byte[] buffer = new byte[128 * 1024];
            long remaining = length;
            while (remaining != 0) {
                int read = body.read(buffer, 0, remaining < 0 ? buffer.length
                        : (int) Math.min(remaining, buffer.length));
                if (read < 0) {
                    if (remaining > 0) throw new IOException("Resource shortened during transfer");
                    break;
                }
                if (read == 0) continue;
                out.write(buffer, 0, read);
                out.flush();
                progress.accept(read);
                if (remaining > 0) remaining -= read;
            }
        }
    }

    @Override public void close() throws IOException {
        if (owner != null) owner.close();
        else if (body != null) body.close();
    }

    static String date(long millis) {
        SimpleDateFormat f = new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("GMT"));
        return f.format(new Date(millis));
    }

    static String reason(int status) {
        switch (status) {
            case 200: return "OK";
            case 201: return "Created";
            case 204: return "No Content";
            case 206: return "Partial Content";
            case 207: return "Multi-Status";
            case 304: return "Not Modified";
            case 400: return "Bad Request";
            case 401: return "Unauthorized";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 405: return "Method Not Allowed";
            case 408: return "Request Timeout";
            case 409: return "Conflict";
            case 411: return "Length Required";
            case 412: return "Precondition Failed";
            case 413: return "Content Too Large";
            case 415: return "Unsupported Media Type";
            case 416: return "Range Not Satisfiable";
            case 417: return "Expectation Failed";
            case 431: return "Request Header Fields Too Large";
            case 500: return "Internal Server Error";
            case 501: return "Not Implemented";
            case 502: return "Bad Gateway";
            case 503: return "Service Unavailable";
            case 507: return "Insufficient Storage";
            default: return "Error";
        }
    }
}
