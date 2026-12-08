package dev.mobilewebdav.core;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.List;

final class DavHandler {
    private final ResourceStore store;
    private final byte[] credentials;
    private final DavMutations mutations;

    DavHandler(ResourceStore store, String username, String password) {
        if (username.isEmpty() || username.contains(":") || password.isEmpty()) {
            throw new IllegalArgumentException("Username and password are required");
        }
        this.store = store;
        mutations = new DavMutations(store);
        credentials = (username + ":" + password).getBytes(StandardCharsets.UTF_8);
    }

    boolean authenticated(HttpRequest request) {
        String auth = request.header("authorization");
        if (auth == null || !auth.regionMatches(true, 0, "Basic ", 0, 6)) return false;
        try {
            return MessageDigest.isEqual(credentials, Base64.getDecoder().decode(auth.substring(6).trim()));
        } catch (IllegalArgumentException e) { return false; }
    }

    HttpResponse unauthorized() {
        return HttpResponse.error(401, "Authentication required")
                .header("WWW-Authenticate", "Basic realm=\"Mobile WebDAV\", charset=\"UTF-8\"");
    }

    /** Reject writes before consuming uploads or accepting Expect: 100-continue. */
    HttpResponse preflight(HttpRequest request) {
        if (!DavMutations.supports(request.method)) {
            return request.method.equals("OPTIONS") || request.method.equals("PROPFIND")
                    || request.method.equals("GET") || request.method.equals("HEAD") ? null
                    : HttpResponse.error(405, "Method unsupported");
        }
        try {
            synchronized (mutations) { mutations.preflight(request); }
            return null;
        } catch (HttpRequest.Failure e) { return HttpResponse.error(e.status, e.getMessage()); }
        catch (IllegalArgumentException e) { return HttpResponse.error(400, "Invalid path"); }
        catch (SecurityException e) { return HttpResponse.error(403, "Directory write permission unavailable"); }
        catch (IOException e) { return HttpResponse.error(503, "Document provider unavailable"); }
    }

    HttpResponse handle(HttpRequest request) {
        try {
            if (!authenticated(request)) return unauthorized();
            if ("OPTIONS".equals(request.method)) {
                ResourceStore.Node node = mutations.resolve(DavPath.parse(request.target).segments);
                boolean writable = node != null && store.writable(node);
                // Clients discover server capabilities at the virtual root, even though
                // creating or deleting mounts there is forbidden.
                if (node != null && node.id.isEmpty()) {
                    for (ResourceStore.Node child : store.children(node)) writable |= store.writable(child);
                }
                return HttpResponse.text(200, "text/plain", "").header("Allow", HttpResponse.READ_METHODS
                        + (writable ? ", " + DavMutations.METHODS : ""));
            }
            if (DavMutations.supports(request.method)) {
                synchronized (mutations) {
                    return mutations.handle(request).header("Allow", HttpResponse.READ_METHODS + ", " + DavMutations.METHODS);
                }
            }
            if (!"GET".equals(request.method) && !"HEAD".equals(request.method) && !"PROPFIND".equals(request.method)) {
                return HttpResponse.error(405, "Method unsupported");
            }
            DavPath path = DavPath.parse(request.target);
            ResourceStore.Node node = store.root();
            for (String segment : path.segments) {
                if (node == null || !node.directory) return HttpResponse.error(404, "Not found");
                node = store.child(node, segment);
            }
            if (node == null) return HttpResponse.error(404, "Not found");
            if ("PROPFIND".equals(request.method)) return propfind(request, node, path);
            String etag = request.header("if-none-match");
            if (etag != null && (etag.equals("*") || etag.equals(node.etag()))) {
                return HttpResponse.text(304, node.mime, "").header("ETag", node.etag());
            }
            if (node.directory) return listing(node, path);
            return file(request, node);
        } catch (HttpRequest.Failure e) {
            return HttpResponse.error(e.status, e.getMessage());
        } catch (IllegalArgumentException e) {
            return HttpResponse.error(400, "Invalid path");
        } catch (SecurityException e) {
            return HttpResponse.error(403, "Directory permission unavailable; select the folder again");
        } catch (SocketTimeoutException e) {
            return HttpResponse.error(408, "Request timed out");
        } catch (IOException e) {
            return HttpResponse.error(503, "Document provider unavailable");
        }
    }

    private HttpResponse propfind(HttpRequest request, ResourceStore.Node node, DavPath path) throws IOException {
        String depth = request.header("depth");
        if (depth == null || "infinity".equalsIgnoreCase(depth)) {
            return HttpResponse.text(403, "application/xml; charset=utf-8",
                    "<?xml version=\"1.0\"?><d:error xmlns:d=\"DAV:\"><d:propfind-finite-depth/></d:error>");
        }
        if (!depth.equals("0") && !depth.equals("1")) throw new HttpRequest.Failure(400, "Invalid Depth");
        Propfind selection = Propfind.parse(request.body);
        StringBuilder b = new StringBuilder("<?xml version=\"1.0\" encoding=\"utf-8\"?><d:multistatus xmlns:d=\"DAV:\">");
        String base = path.href(node.directory);
        selection.append(b, node, base);
        if (node.directory && depth.equals("1")) {
            for (ResourceStore.Node child : store.children(node)) {
                selection.append(b, child, base + DavPath.encode(child.name) + (child.directory ? "/" : ""));
            }
        }
        return HttpResponse.text(207, "application/xml; charset=utf-8", b.append("</d:multistatus>").toString());
    }

    private HttpResponse listing(ResourceStore.Node directory, DavPath path) throws IOException {
        List<ResourceStore.Node> children = store.children(directory);
        children.sort((a, b) -> a.directory != b.directory ? (a.directory ? -1 : 1) : a.name.compareToIgnoreCase(b.name));
        String base = path.href(true);
        StringBuilder b = new StringBuilder("<!doctype html><html lang=\"zh-CN\"><meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                + "<title>Mobile WebDAV</title><style>body{font:16px system-ui;margin:32px auto;padding:0 20px;max-width:900px;"
                + "background:#f5f7fb;color:#16304d}a{color:#1256af;text-decoration:none}li{padding:16px;background:white;"
                + "margin:8px 0;border-radius:12px;list-style:none;overflow-wrap:anywhere}ul{padding:0}"
                + "small{color:#66758a;float:right}h1{font-size:24px}</style><h1>");
        b.append(DavPath.xml(directory.name)).append("</h1><p>手机文件 · ")
                .append(store.writable(directory) ? "读写共享" : directory.id.isEmpty() ? "目录共享" : "只读共享").append("</p><ul>");
        if (!path.segments.isEmpty()) b.append("<li><a href=\"../\">← 上级目录</a></li>");
        for (ResourceStore.Node node : children) {
            b.append("<li><a href=\"").append(DavPath.xml(base + DavPath.encode(node.name) + (node.directory ? "/" : "")))
                    .append("\">").append(node.directory ? "📁 " : node.mime.startsWith("image/") ? "🖼 "
                            : node.mime.startsWith("video/") ? "▶ " : "📄 ").append(DavPath.xml(node.name))
                    .append("</a><small>").append(node.directory ? "文件夹" : node.size < 0 ? "大小未知" : node.size + " B")
                    .append("</small></li>");
        }
        return HttpResponse.text(200, "text/html; charset=utf-8", b.append("</ul></html>").toString())
                .header("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; media-src 'self'; frame-ancestors 'none'");
    }

    private HttpResponse file(HttpRequest request, ResourceStore.Node node) throws IOException {
        ResourceStore.ReadHandle handle = store.open(node);
        try {
            long size = handle.size() >= 0 ? handle.size() : node.size;
            boolean ranged = handle.seekable() && size >= 0;
            String range = "HEAD".equals(request.method) ? null : request.header("range");
            String ifRange = request.header("if-range");
            // Weak ETags cannot satisfy If-Range. A date must exactly match the validator.
            if (ifRange != null && !ifRange.equals(HttpResponse.date(node.modified))) range = null;
            long offset = 0, length = size;
            int status = 200;
            if (range != null && ranged) {
                // HTTP permits ignoring multiple ranges; send the full representation.
                if (range.startsWith("bytes=") && range.indexOf(',') < 0) {
                    String[] pair = range.substring(6).split("-", -1);
                    try {
                        if (pair.length != 2 || size == 0) throw new NumberFormatException();
                        if (pair[0].isEmpty()) {
                            long suffix = positive(pair[1]);
                            if (suffix == 0) throw new NumberFormatException();
                            offset = size - Math.min(size, suffix);
                        } else {
                            offset = positive(pair[0]);
                        }
                        long end = pair[0].isEmpty() || pair[1].isEmpty() ? size - 1 : positive(pair[1]);
                        if (offset >= size || end < offset) throw new NumberFormatException();
                        end = Math.min(end, size - 1);
                        length = end - offset + 1;
                        handle.seek(offset);
                        status = 206;
                    } catch (NumberFormatException e) {
                        handle.close();
                        return HttpResponse.error(416, "Invalid byte range")
                                .header("Content-Range", "bytes */" + size);
                    }
                }
            }
            HttpResponse response = new HttpResponse(status, node.mime, handle.stream(), length, handle)
                    .header("Accept-Ranges", ranged ? "bytes" : "none").header("ETag", node.etag())
                    .header("Last-Modified", HttpResponse.date(node.modified));
            if (status == 206) response.header("Content-Range", "bytes " + offset + "-" + (offset + length - 1) + "/" + size);
            return response;
        } catch (Exception e) {
            handle.close();
            throw e;
        }
    }

    private static long positive(String number) {
        if (!number.matches("[0-9]+")) throw new NumberFormatException();
        return Long.parseLong(number);
    }
}
