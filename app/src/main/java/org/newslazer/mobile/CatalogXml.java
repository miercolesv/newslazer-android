package org.newslazer.mobile;

import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.TreeMap;
import javax.xml.parsers.ParserConfigurationException;
import javax.xml.parsers.SAXParserFactory;
import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.XMLReader;
import org.xml.sax.ext.DefaultHandler2;

/** Reads the desktop catalog's release metadata and ordered Usenet article IDs. */
final class CatalogXml {
    private static final int MAX_SEGMENTS = 100000;
    private static final int MAX_FILES = 4000;
    private static final int MAX_RESULTS = 1000;

    private CatalogXml() {}

    static final class Result {
        final String id, title, date;
        final String index, scope, num;
        final long bytes;
        final List<Nzb.Entry> entries;

        private Result(String id, String title, String date, String index, String scope, String num,
                long bytes, List<Nzb.Entry> entries) {
            this.id = id;
            this.title = title;
            this.date = date;
            this.index = index;
            this.scope = scope;
            this.num = num;
            this.bytes = bytes;
            this.entries = Collections.unmodifiableList(new ArrayList<>(entries));
        }
    }

    static List<Result> parse(byte[] xml) throws IOException {
        if (xml == null || xml.length > CatalogFrames.MAX_BYTES) throw invalid();
        return parse(new ByteArrayInputStream(xml));
    }

    static List<Result> parse(InputStream xml) throws IOException {
        CatalogHandler handler = decode(xml);
        if (!handler.sawCatalog || handler.error) throw invalid();
        return Collections.unmodifiableList(handler.results);
    }

    static void requireLogin(byte[] xml) throws IOException {
        if (xml == null || xml.length > CatalogFrames.MAX_BYTES) throw invalid();
        requireLogin(new ByteArrayInputStream(xml));
    }

    static void requireLogin(InputStream xml) throws IOException {
        CatalogHandler handler = decode(xml);
        if (!handler.login || handler.error)
            throw new IOException("Catalog sign-in was not accepted.");
    }

    private static CatalogHandler decode(InputStream xml) throws IOException {
        if (xml == null) throw invalid();
        XmlInput input = new XmlInput(xml);
        CatalogHandler handler = new CatalogHandler();
        try {
            SAXParserFactory factory = SAXParserFactory.newInstance();
            factory.setNamespaceAware(true);
            XMLReader reader = factory.newSAXParser().getXMLReader();
            reader.setFeature("http://xml.org/sax/features/external-general-entities", false);
            reader.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            reader.setProperty("http://xml.org/sax/properties/lexical-handler", handler);
            reader.setEntityResolver(handler);
            reader.setContentHandler(handler);
            reader.setErrorHandler(handler);
            reader.parse(new InputSource(input));
            // Finish validating the frame even if this parser stopped without reading EOF.
            if (input.read() != -1) throw invalid();
        } catch (ParserConfigurationException | SAXException e) {
            throw invalid();
        }
        return handler;
    }

    /** Enforces the same limit for frame streams and other transport inputs. */
    private static final class XmlInput extends FilterInputStream {
        private int remaining = CatalogFrames.MAX_BYTES;

        XmlInput(InputStream source) {
            super(source);
        }

        @Override public int read() throws IOException {
            int value = in.read();
            if (value != -1 && remaining-- == 0) throw invalid();
            return value;
        }

        @Override public int read(byte[] buffer, int offset, int count) throws IOException {
            int actual = in.read(buffer, offset, Math.min(remaining + 1, count));
            if (actual > remaining) throw invalid();
            if (actual > 0) remaining -= actual;
            return actual;
        }

        @Override public void close() {
            // The caller owns the stream. Some SAX parsers close inputs before returning.
        }
    }

    private static IOException invalid() {
        return new IOException("The catalog did not return valid release data.");
    }

    private static final class CatalogHandler extends DefaultHandler2 {
        final List<Result> results = new ArrayList<>();
        final List<Nzb.Entry> entries = new ArrayList<>();
        final TreeMap<Integer, String> parts = new TreeMap<>();
        final StringBuilder field = new StringBuilder();
        int depth, groupsDepth, groupDepth, filesDepth, fileDepth, articlesDepth, articleDepth;
        int fieldDepth, articleNumber, filesSeen, segmentsSeen;
        long expectedFiles, expectedParts, releaseSize;
        boolean sawCatalog, seenArticles, isComplete, login, error;
        int bodyDepth;
        String id, title, date, index, scope, num, fileName, messageId;

        @Override public void startDTD(String name, String publicId, String systemId) throws SAXException {
            throw new SAXException("Catalog declarations are unsupported.");
        }

        @Override public InputSource resolveEntity(String name, String publicId, String baseURI, String systemId)
                throws SAXException {
            throw new SAXException("External entities are unsupported.");
        }

        @Override public void startElement(String namespace, String name, String qualifiedName, Attributes attributes)
                throws SAXException {
            if (++depth > 32 || fieldDepth != 0) throw malformed();
            if (depth == 2 && "body".equals(name)) bodyDepth = depth;
            if (bodyDepth == 2 && depth == 3 && "login".equals(name))
                login = !"false".equals(attributes.getValue("success"));
            if ("error".equals(name) || "login-failed".equals(name)) error = true;
            if (groupDepth == 0) {
                if (groupsDepth == 0 && "groups".equals(name)) {
                    sawCatalog = true;
                    groupsDepth = depth;
                } else if ("group".equals(name) && (groupsDepth != 0 ? depth == groupsDepth + 1
                        : depth <= 2 || depth == bodyDepth + 1 || attributes.getValue("group-id") != null)) {
                    sawCatalog = true;
                    groupDepth = depth;
                    id = attr(attributes, "group-id", 512);
                    title = "";
                    index = scope = num = "";
                    date = attr(attributes, "timestamp", 128);
                    releaseSize = number(attributes, "size", Long.MAX_VALUE);
                    expectedFiles = number(attributes, "files", MAX_FILES);
                    entries.clear();
                    isComplete = true;
                }
            } else if (depth == groupDepth + 1 && "id".equals(name)) {
                String item = attr(attributes, "item", 512);
                if (!item.isEmpty()) {
                    id = item;
                    index = attr(attributes, "index", 128);
                    scope = attr(attributes, "scope", 128);
                    num = attr(attributes, "num", 32);
                }
            } else if (depth == groupDepth + 1 && "title".equals(name)) {
                capture();
            } else if (depth == groupDepth + 1 && "files".equals(name)) {
                filesDepth = depth;
            } else if (filesDepth != 0 && depth == filesDepth + 1 && "file".equals(name)) {
                if (++filesSeen > MAX_FILES) throw malformed();
                fileDepth = depth;
                expectedParts = number(attributes, "articles", MAX_SEGMENTS);
                fileName = "";
                seenArticles = false;
                parts.clear();
            } else if (fileDepth != 0 && depth == fileDepth + 1 && "name".equals(name)) {
                capture();
            } else if (fileDepth != 0 && depth == fileDepth + 1 && "articles".equals(name)) {
                if (seenArticles) throw malformed();
                seenArticles = true;
                articlesDepth = depth;
            } else if (articlesDepth != 0 && depth == articlesDepth + 1 && "article".equals(name)) {
                if (++segmentsSeen > MAX_SEGMENTS) throw malformed();
                articleDepth = depth;
                articleNumber = (int) number(attributes, "number", MAX_SEGMENTS);
                if (articleNumber <= 0) throw malformed();
                number(attributes, "bytes", Long.MAX_VALUE);
                messageId = null;
            } else if (articleDepth != 0 && depth == articleDepth + 1 && "message-id".equals(name)) {
                if (messageId != null) throw malformed();
                capture();
            }
        }

        private void capture() {
            field.setLength(0);
            fieldDepth = depth;
        }

        @Override public void characters(char[] buffer, int start, int length) throws SAXException {
            if (fieldDepth == 0) return;
            if (field.length() + length > 4096) throw malformed();
            field.append(buffer, start, length);
        }

        @Override public void endElement(String namespace, String name, String qualifiedName) throws SAXException {
            if (depth == fieldDepth) {
                String value = field.toString().trim();
                if ("title".equals(name)) title = value;
                else if ("name".equals(name)) fileName = value;
                else messageId = value;
                fieldDepth = 0;
            }
            if (depth == articleDepth) {
                if (messageId == null || messageId.isEmpty() || parts.put(articleNumber, messageId) != null)
                    throw malformed();
                articleDepth = 0;
            } else if (depth == articlesDepth) {
                articlesDepth = 0;
            } else if (depth == fileDepth) {
                finishFile();
                fileDepth = 0;
            } else if (depth == filesDepth) {
                filesDepth = 0;
            } else if (depth == groupDepth) {
                if (results.size() >= MAX_RESULTS || (title.isEmpty() && id.isEmpty())) throw malformed();
                List<Nzb.Entry> downloadable = isComplete && (expectedFiles < 0 || entries.size() == expectedFiles)
                        ? entries : Collections.emptyList();
                results.add(new Result(id, title.isEmpty() ? id : title, date,
                        index, scope, num, Math.max(releaseSize, 0), downloadable));
                groupDepth = 0;
            } else if (depth == groupsDepth) {
                groupsDepth = 0;
            }
            if (depth == bodyDepth) bodyDepth = 0;
            depth--;
        }

        private void finishFile() throws SAXException {
            if (!seenArticles) {
                isComplete = false;
                return;
            }
            if (fileName.isEmpty() || parts.isEmpty() || parts.lastKey() != parts.size()
                    || (expectedParts >= 0 && parts.size() != expectedParts))
                throw malformed();
            try {
                entries.add(Nzb.fromHeaders(fileName, new ArrayList<>(parts.values())));
            } catch (IOException e) {
                throw malformed();
            }
        }

        private static String attr(Attributes attributes, String name, int maximum) throws SAXException {
            String value = attributes.getValue(name);
            if (value == null) return "";
            if (value.length() > maximum) throw malformed();
            return value.trim();
        }

        private static long number(Attributes attributes, String name, long maximum) throws SAXException {
            String value = attr(attributes, name, 32);
            if (value.isEmpty()) return -1;
            try {
                long number = Long.parseLong(value);
                if (number >= 0 && number <= maximum) return number;
            } catch (NumberFormatException ignored) {
                // Treat invalid fields like malformed XML.
            }
            throw malformed();
        }

        private static SAXException malformed() {
            return new SAXException("Invalid release data.");
        }
    }
}
