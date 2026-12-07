package dev.mobilewebdav.core;

import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;

final class Propfind {
    private static final List<String> KNOWN = Arrays.asList("displayname", "resourcetype",
            "getcontentlength", "getcontenttype", "getlastmodified", "getetag",
            "supportedlock", "lockdiscovery");
    static final class Property {
        final String namespace, name;
        Property(String namespace, String name) {
            this.namespace = namespace == null ? "" : namespace;
            this.name = name;
        }
    }
    final List<Property> requested = new ArrayList<>();
    boolean namesOnly;

    static Propfind parse(byte[] body) throws HttpRequest.Failure {
        Propfind result = new Propfind();
        if (body.length == 0) { result.addKnown(); return result; }
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setExpandEntityReferences(false);
            DocumentBuilder builder = factory.newDocumentBuilder();
            // Android and desktop JAXP support different feature flags. Reject DTDs
            // in the parser itself and deny external resolution on both platforms.
            builder.setEntityResolver((publicId, systemId) -> {
                throw new SAXException("External entities are forbidden");
            });
            builder.setErrorHandler(new DefaultHandler() {
                @Override public void error(org.xml.sax.SAXParseException e) throws SAXException { throw e; }
                @Override public void fatalError(org.xml.sax.SAXParseException e) throws SAXException { throw e; }
            });
            String ascii = new String(body, java.nio.charset.StandardCharsets.UTF_8);
            if (ascii.toUpperCase(Locale.ROOT).contains("<!DOCTYPE")
                    || ascii.toUpperCase(Locale.ROOT).contains("<!ENTITY")
                    || ascii.indexOf('\0') >= 0) {
                throw new SAXException("DTDs and entities are forbidden");
            }
            Element root = builder.parse(new ByteArrayInputStream(body)).getDocumentElement();
            if (!"DAV:".equals(root.getNamespaceURI()) || !"propfind".equals(root.getLocalName())) {
                throw new SAXException("Expected DAV:propfind");
            }
            int modes = 0;
            Element include = null;
            for (Node child = root.getFirstChild(); child != null; child = child.getNextSibling()) {
                if (!(child instanceof Element) || !"DAV:".equals(child.getNamespaceURI())) continue;
                switch (child.getLocalName()) {
                    case "allprop":
                        modes++; result.addKnown(); break;
                    case "propname":
                        modes++; result.namesOnly = true; result.addKnown(); break;
                    case "prop":
                        modes++; result.addChildren((Element) child); break;
                    case "include":
                        include = (Element) child; break;
                    default: break;
                }
            }
            if (modes != 1) throw new SAXException("Expected one property selection");
            if (include != null) result.addChildren(include);
            return result;
        } catch (Exception e) {
            throw new HttpRequest.Failure(400, "Invalid PROPFIND XML");
        }
    }

    private void addKnown() {
        for (String name : KNOWN) requested.add(new Property("DAV:", name));
    }

    private void addChildren(Element parent) {
        for (Node child = parent.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (child instanceof Element) {
                requested.add(new Property(child.getNamespaceURI(), child.getLocalName() == null
                        ? child.getNodeName() : child.getLocalName()));
            }
        }
    }

    void append(StringBuilder b, ResourceStore.Node node, String href) {
        b.append("<d:response><d:href>").append(DavPath.xml(href)).append("</d:href>");
        StringBuilder ok = new StringBuilder(), missing = new StringBuilder();
        int prefix = 0;
        for (Property property : requested) {
            boolean known = "DAV:".equals(property.namespace) && KNOWN.contains(property.name);
            if ("getcontentlength".equals(property.name) && node.size < 0 && !node.directory) known = false;
            String tag = property.namespace.isEmpty() ? property.name : "p" + prefix++ + ":" + property.name;
            StringBuilder target = known ? ok : missing;
            target.append('<').append(tag);
            if (!property.namespace.isEmpty()) {
                target.append(" xmlns:").append(tag, 0, tag.indexOf(':'))
                        .append("=\"").append(DavPath.xml(property.namespace)).append('"');
            }
            if (namesOnly || !known) target.append("/>");
            else target.append('>').append(value(node, property.name)).append("</").append(tag).append('>');
        }
        appendStatus(b, ok, 200);
        appendStatus(b, missing, 404);
        if (requested.isEmpty()) appendStatus(b, new StringBuilder(" "), 200);
        b.append("</d:response>");
    }

    private static void appendStatus(StringBuilder b, StringBuilder properties, int status) {
        if (properties.length() == 0) return;
        b.append("<d:propstat><d:prop>").append(properties).append("</d:prop><d:status>HTTP/1.1 ")
                .append(status).append(' ').append(HttpResponse.reason(status))
                .append("</d:status></d:propstat>");
    }

    private static String value(ResourceStore.Node node, String property) {
        switch (property) {
            case "displayname": return DavPath.xml(node.name);
            case "resourcetype": return node.directory ? "<d:collection/>" : "";
            case "getcontentlength": return Long.toString(node.directory ? 0 : node.size);
            case "getcontenttype": return DavPath.xml(node.directory ? "httpd/unix-directory" : node.mime);
            case "getlastmodified": return HttpResponse.date(node.modified);
            case "getetag": return DavPath.xml(node.etag());
            default: return "";
        }
    }
}
