package dev.mobilewebdav.core;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;

/** Shared mutation policy; callers serialize resolution and writes to avoid overwrite races. */
final class DavMutations {
    static final String METHODS = "PUT, MKCOL, DELETE, MOVE, COPY";
    private final ResourceStore store;

    DavMutations(ResourceStore store) { this.store = store; }
    static boolean supports(String method) {
        return method.equals("PUT") || method.equals("MKCOL") || method.equals("DELETE")
                || method.equals("MOVE") || method.equals("COPY");
    }
    ResourceStore.Node resolve(List<String> segments) throws IOException {
        ResourceStore.Node node = store.root();
        for (String name : segments) {
            if (node == null || !node.directory) return null;
            node = store.child(node, name);
        }
        return node;
    }
    private ResourceStore.Node parent(DavPath path) throws IOException {
        if (path.segments.isEmpty()) throw new HttpRequest.Failure(403, "Cannot modify the server root");
        ResourceStore.Node parent = resolve(path.segments.subList(0, path.segments.size() - 1));
        if (parent == null || !parent.directory) throw new HttpRequest.Failure(409, "Parent directory does not exist");
        return parent;
    }
    private void writable(ResourceStore.Node node) throws HttpRequest.Failure {
        if (!store.writable(node)) throw new HttpRequest.Failure(403, "This directory is read-only");
    }
    private void movable(DavPath path) throws HttpRequest.Failure {
        if (path.segments.size() <= 1) throw new HttpRequest.Failure(403, "Cannot delete or move a share root");
    }
    void preflight(HttpRequest request) throws IOException {
        DavPath path = DavPath.parse(request.target);
        ResourceStore.Node parent = parent(path);
        if (!request.method.equals("COPY")) writable(parent);
        ResourceStore.Node node = resolve(path.segments);
        if (request.method.equals("DELETE") || request.method.equals("MOVE")) {
            movable(path);
            if (node == null) throw new HttpRequest.Failure(404, "Not found");
            writable(node);
        }
        conditions(request, node);
        if (request.method.equals("PUT")) {
            if (request.header("content-length") == null && request.header("transfer-encoding") == null)
                throw new HttpRequest.Failure(411, "Content-Length or chunked encoding required");
            if (node != null && node.directory) throw new HttpRequest.Failure(405, "Cannot PUT a directory");
            if (request.header("content-range") != null) throw new HttpRequest.Failure(400, "Partial PUT unsupported");
        } else if (request.method.equals("MKCOL")) {
            if (node != null) throw new HttpRequest.Failure(405, "Resource already exists");
            if (request.bodyLength() != 0) throw new HttpRequest.Failure(415, "MKCOL body unsupported");
        } else if (request.method.equals("MOVE") || request.method.equals("COPY")) {
            if (node == null) throw new HttpRequest.Failure(404, "Not found");
            DavPath target = destination(request);
            // Reject both descendant and ancestor destinations before resolving or deleting anything.
            if (prefix(path.segments, target.segments) || prefix(target.segments, path.segments))
                throw new HttpRequest.Failure(403, "Source and destination overlap");
            writable(parent(target));
            ResourceStore.Node existing = resolve(target.segments);
            if (existing != null) {
                movable(target);
                writable(existing);
            }
            String overwrite = request.header("overwrite");
            if (overwrite != null && !overwrite.equals("T") && !overwrite.equals("F"))
                throw new HttpRequest.Failure(400, "Invalid Overwrite");
            if (existing != null && "F".equals(overwrite)) throw new HttpRequest.Failure(412, "Destination exists");
            String depth = request.header("depth");
            if (depth != null && !depth.equals("infinity") && !(request.method.equals("COPY") && depth.equals("0")))
                throw new HttpRequest.Failure(400, "Invalid Depth for transfer");
        }
    }
    private static boolean prefix(List<String> first, List<String> second) {
        return first.size() <= second.size() && second.subList(0, first.size()).equals(first);
    }
    private static void conditions(HttpRequest request, ResourceStore.Node node) throws HttpRequest.Failure {
        // Lock tokens are not implemented; never silently ignore a client's DAV condition.
        if (request.header("if") != null) throw new HttpRequest.Failure(412, "DAV lock conditions unsupported");
        String match = request.header("if-match"), none = request.header("if-none-match");
        if (match != null && (node == null || !match.trim().equals("*")))
            throw new HttpRequest.Failure(412, "If-Match failed");
        if (none != null && node != null) {
            for (String value : none.split(","))
                if (value.trim().equals("*") || value.trim().equals(node.etag()))
                    throw new HttpRequest.Failure(412, "If-None-Match failed");
        }
    }
    private DavPath destination(HttpRequest request) throws HttpRequest.Failure {
        String value = request.header("destination");
        if (value == null) throw new HttpRequest.Failure(400, "Destination required");
        try {
            URI uri = new URI(value);
            if (uri.getRawQuery() != null || uri.getRawFragment() != null || uri.getRawUserInfo() != null)
                throw new HttpRequest.Failure(400, "Invalid Destination");
            if (uri.isAbsolute() || uri.getRawAuthority() != null) {
                String host = request.header("host");
                if (!"http".equalsIgnoreCase(uri.getScheme()) || host == null
                        || uri.getRawAuthority() == null || !uri.getRawAuthority().equalsIgnoreCase(host))
                    throw new HttpRequest.Failure(502, "Destination must be on this server");
            }
            return DavPath.parse(uri.getRawPath());
        } catch (URISyntaxException | IllegalArgumentException | NullPointerException e) {
            throw new HttpRequest.Failure(400, "Invalid Destination");
        }
    }
    HttpResponse handle(HttpRequest request) throws IOException {
        request.activity.touch();
        preflight(request);
        DavPath path = DavPath.parse(request.target);
        ResourceStore.Node parent = parent(path), node = resolve(path.segments);
        String name = path.segments.get(path.segments.size() - 1);
        if (request.method.equals("PUT")) {
            boolean created = node == null;
            if (created) node = store.create(parent, name, mime(request));
            try (OutputStream output = store.write(node)) {
                transfer(request.bodyStream, output, request.activity);
            } catch (IOException | RuntimeException e) {
                if (created) try { store.delete(node); } catch (IOException | RuntimeException ignored) {}
                throw e;
            }
            return success(created, path, false);
        }
        if (request.method.equals("MKCOL")) {
            store.create(parent, name, "httpd/unix-directory");
            return success(true, path, true);
        }
        if (request.method.equals("DELETE")) {
            store.delete(node);
            return HttpResponse.text(204, "text/plain", "");
        }
        DavPath target = destination(request);
        ResourceStore.Node targetParent = parent(target), existing = resolve(target.segments);
        String targetName = target.segments.get(target.segments.size() - 1);
        if (existing != null) store.delete(existing);
        if (request.method.equals("MOVE") && parent.id.equals(targetParent.id)) {
            ResourceStore.Node renamed = store.rename(node, parent, targetName);
            if (renamed != null) return success(existing == null, target, node.directory);
        }
        copy(node, targetParent, targetName, !"0".equals(request.header("depth")), 0, request.activity);
        if (request.method.equals("MOVE")) store.delete(node);
        return success(existing == null, target, node.directory);
    }
    private void copy(ResourceStore.Node source, ResourceStore.Node parent, String name, boolean recursive, int depth,
                      HttpRequest.Activity activity)
            throws IOException {
        activity.touch();
        if (depth > 64) throw new HttpRequest.Failure(507, "Directory tree too deep");
        ResourceStore.Node target = store.create(parent, name, source.directory ? "httpd/unix-directory" : source.mime);
        try {
            if (source.directory) {
                if (recursive) for (ResourceStore.Node child : store.children(source))
                    copy(child, target, child.name, true, depth + 1, activity);
            } else {
                try (ResourceStore.ReadHandle input = store.open(source); OutputStream output = store.write(target)) {
                    transfer(input.stream(), output, activity);
                }
            }
        } catch (IOException | RuntimeException e) {
            try { store.delete(target); } catch (IOException | RuntimeException ignored) {}
            throw e;
        }
    }
    private static String mime(HttpRequest request) {
        String type = request.header("content-type");
        if (type != null) type = type.split(";", 2)[0].trim();
        return type != null && type.matches("[A-Za-z0-9!#$&^_.+-]+/[A-Za-z0-9!#$&^_.+-]+")
                && !type.equals("httpd/unix-directory") ? type : "application/octet-stream";
    }
    private static void transfer(InputStream input, OutputStream output, HttpRequest.Activity activity) throws IOException {
        byte[] buffer = new byte[128 * 1024];
        int count;
        while ((count = input.read(buffer)) != -1) {
            if (count > 0) {
                activity.touch();
                output.write(buffer, 0, count);
                activity.touch();
            }
        }
    }
    private static HttpResponse success(boolean created, DavPath path, boolean directory) {
        HttpResponse response = HttpResponse.text(created ? 201 : 204, "text/plain", "");
        if (created) response.header("Location", path.href(directory));
        return response;
    }
}
