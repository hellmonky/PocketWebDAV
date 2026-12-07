package dev.mobilewebdav.core;

import java.net.URLDecoder;
import java.net.URLEncoder;
import java.io.UnsupportedEncodingException;
import java.util.ArrayList;
import java.util.List;

final class DavPath {
    final List<String> segments;

    private DavPath(List<String> segments) { this.segments = segments; }

    static DavPath parse(String target) {
        if (!target.startsWith("/") || target.startsWith("//") || target.indexOf('#') >= 0) {
            throw new IllegalArgumentException("Expected an absolute path");
        }
        int query = target.indexOf('?');
        String raw = query < 0 ? target : target.substring(0, query);
        List<String> segments = new ArrayList<>();
        for (String part : raw.split("/", -1)) {
            if (part.isEmpty()) continue;
            // URLDecoder is for forms; a literal '+' in a path must remain '+'.
            String decoded;
            try { decoded = URLDecoder.decode(part.replace("+", "%2B"), "UTF-8"); }
            catch (UnsupportedEncodingException impossible) { throw new AssertionError(impossible); }
            if (decoded.equals(".") || decoded.equals("..") || decoded.indexOf('/') >= 0
                    || decoded.indexOf('\\') >= 0 || decoded.codePoints().anyMatch(c -> c < 32 || c == 127)) {
                throw new IllegalArgumentException("Invalid path component");
            }
            segments.add(decoded);
            if (segments.size() > 64) throw new IllegalArgumentException("Path too deep");
        }
        return new DavPath(segments);
    }

    String href(boolean directory) {
        StringBuilder b = new StringBuilder("/");
        for (int i = 0; i < segments.size(); i++) {
            if (i > 0) b.append('/');
            b.append(encode(segments.get(i)));
        }
        if (directory && b.length() > 1) b.append('/');
        return b.toString();
    }

    static String encode(String name) {
        try { return URLEncoder.encode(name, "UTF-8").replace("+", "%20"); }
        catch (UnsupportedEncodingException impossible) { throw new AssertionError(impossible); }
    }

    static String xml(String value) {
        StringBuilder out = new StringBuilder();
        value.codePoints().filter(c -> c == 9 || c == 10 || c == 13
                || (c >= 32 && c <= 0xD7FF) || (c >= 0xE000 && c <= 0xFFFD)
                || (c >= 0x10000 && c <= 0x10FFFF)).forEach(out::appendCodePoint);
        return out.toString().replace("&", "&amp;").replace("<", "&lt;")
                .replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;");
    }
}
