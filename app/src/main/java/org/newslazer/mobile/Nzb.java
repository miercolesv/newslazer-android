package org.newslazer.mobile;

import java.io.BufferedReader;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.PushbackInputStream;
import java.io.StringReader;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import javax.xml.parsers.ParserConfigurationException;
import javax.xml.parsers.SAXParserFactory;
import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.XMLReader;
import org.xml.sax.helpers.DefaultHandler;

public final class Nzb {
    private static final String NAMESPACE = "http://www.newzbin.com/DTD/2003/nzb";
    private static final int MAX_BYTES = 16 * 1024 * 1024;
    private static final int MAX_PROLOG = 16 * 1024;
    private static final int MAX_FILES = 4000;
    private static final int MAX_SEGMENTS = 100000;
    private static final int MAX_ID_LENGTH = 248;

    private Nzb() {}

    static Entry fromHeaders(String name, List<String> messageIds) throws IOException {
        if (messageIds.isEmpty() || messageIds.size() > MAX_SEGMENTS)
            throw new IOException("Invalid article count");
        List<String> ids = new ArrayList<>();
        for (String id : messageIds) {
            if (id.startsWith("<") && id.endsWith(">")) id = id.substring(1,id.length()-1);
            if (!id.matches("[!-;=?-~]{1,248}")) throw new IOException("Invalid message ID");
            ids.add(id);
        }
        return new Entry(filename(name,1), 0, ids);
    }

    static Entry restoreEntry(String name, long bytes, List<String> ids) throws IOException {
        if (name.isEmpty() || name.length() > 80 || name.startsWith(".")
                || name.endsWith(".") || name.endsWith(" ") || bytes < 0
                || ids.isEmpty() || ids.size() > MAX_SEGMENTS) {
            throw new IOException("Invalid queued NZB entry.");
        }
        for (int i = 0; i < name.length(); i++) {
            char ch = name.charAt(i);
            if (Character.isISOControl(ch) || "/\\:*?\"<>|".indexOf(ch) >= 0) {
                throw new IOException("Invalid queued filename.");
            }
        }
        for (String id : ids) {
            if (id.isEmpty() || id.length() > MAX_ID_LENGTH) {
                throw new IOException("Invalid queued message ID.");
            }
            for (int i = 0; i < id.length(); i++) {
                char ch = id.charAt(i);
                if (ch < 33 || ch > 126 || ch == '<' || ch == '>') {
                    throw new IOException("Invalid queued message ID.");
                }
            }
        }
        return new Entry(name, bytes, new ArrayList<>(ids));
    }

    public static final class Entry {
        public final String name;
        // The size in the NZB describes encoded article bytes.
        public final long bytes;
        public final List<String> segments;

        private Entry(String name, long bytes, List<String> segments) {
            this.name = name;
            this.bytes = bytes;
            this.segments = Collections.unmodifiableList(segments);
        }
    }

    public static List<Entry> parse(InputStream input) throws IOException {
        BufferedReader reader = openReader(input);
        validateProlog(reader);
        try {
            SAXParserFactory factory = SAXParserFactory.newInstance();
            factory.setNamespaceAware(true);
            XMLReader xml = factory.newSAXParser().getXMLReader();
            xml.setFeature("http://xml.org/sax/features/external-general-entities", false);
            xml.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            xml.setEntityResolver((publicId, systemId) -> new InputSource(new StringReader("")));
            Handler handler = new Handler();
            xml.setContentHandler(handler);
            xml.setErrorHandler(handler);
            xml.parse(new InputSource(reader));
            if (handler.files.isEmpty()) {
                throw new IOException("The NZB does not contain any files");
            }
            return Collections.unmodifiableList(handler.files);
        } catch (ParserConfigurationException | SAXException e) {
            throw new IOException("Invalid NZB: " + e.getMessage(), e);
        }
    }

    private static BufferedReader openReader(InputStream input) throws IOException {
        // The importing caller owns the stream.
        PushbackInputStream source = new PushbackInputStream(new BoundedInput(input), 3);
        byte[] prefix = new byte[3];
        int length = 0;
        while (length < prefix.length) {
            int value = source.read();
            if (value == -1) break;
            prefix[length++] = (byte) value;
        }
        Charset encoding = StandardCharsets.UTF_8;
        int skip = 0;
        if (length >= 2 && prefix[0] == (byte) 0xfe && prefix[1] == (byte) 0xff) {
            encoding = StandardCharsets.UTF_16BE;
            skip = 2;
        } else if (length >= 2 && prefix[0] == (byte) 0xff && prefix[1] == (byte) 0xfe) {
            encoding = StandardCharsets.UTF_16LE;
            skip = 2;
        } else if (length == 3 && prefix[0] == (byte) 0xef
                && prefix[1] == (byte) 0xbb && prefix[2] == (byte) 0xbf) {
            skip = 3;
        } else if (length >= 2 && prefix[0] == 0 && prefix[1] == '<') {
            encoding = StandardCharsets.UTF_16BE;
        } else if (length >= 2 && prefix[0] == '<' && prefix[1] == 0) {
            encoding = StandardCharsets.UTF_16LE;
        }
        source.unread(prefix, skip, length - skip);
        return new BufferedReader(new InputStreamReader(source, encoding.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)));
    }

    // NZB commonly has an external DOCTYPE. Allow that declaration while
    // rejecting internal DTDs before the XML parser can expand their entities.
    private static void validateProlog(BufferedReader reader) throws IOException {
        reader.mark(MAX_PROLOG + 1);
        char[] prefix = new char[MAX_PROLOG];
        int length = 0;
        while (length < prefix.length) {
            int count = reader.read(prefix, length, prefix.length - length);
            if (count < 0) break;
            length += count;
        }
        reader.reset();
        String header = new String(prefix, 0, length);
        int offset = 0;
        while (offset < length) {
            char current = header.charAt(offset);
            if (current == ' ' || current == '\t' || current == '\r' || current == '\n') {
                offset++;
            } else if (header.startsWith("<!--", offset)) {
                offset = after(header, "-->", offset + 4);
            } else if (header.startsWith("<?", offset)) {
                offset = after(header, "?>", offset + 2);
            } else if (header.startsWith("<!DOCTYPE", offset)) {
                offset = afterDoctype(header, offset + 9);
            } else if (current == '<' && offset + 1 < length && header.charAt(offset + 1) != '!') {
                return;
            } else {
                break;
            }
        }
        throw new IOException("Missing NZB root element or XML header exceeds the size limit");
    }

    private static int after(String input, String delimiter, int offset) throws IOException {
        int end = input.indexOf(delimiter, offset);
        if (end < 0) throw new IOException("Incomplete NZB XML header");
        return end + delimiter.length();
    }

    private static int afterDoctype(String input, int offset) throws IOException {
        char quote = 0;
        for (int i = offset; i < input.length(); i++) {
            char ch = input.charAt(i);
            if (quote != 0) {
                if (ch == quote) quote = 0;
            } else if (ch == '\'' || ch == '"') {
                quote = ch;
            } else if (ch == '[') {
                throw new IOException("Internal DTDs are disabled in NZB imports");
            } else if (ch == '>') {
                return i + 1;
            }
        }
        throw new IOException("Incomplete NZB document type declaration");
    }

    private static final class BoundedInput extends FilterInputStream {
        private int remaining = MAX_BYTES;

        BoundedInput(InputStream input) {
            super(input);
        }

        @Override public int read() throws IOException {
            if (remaining == 0) return checkEndOfInput();
            int ch = in.read();
            if (ch >= 0) remaining--;
            return ch;
        }

        @Override public int read(byte[] buffer, int offset, int length) throws IOException {
            if (length == 0) return 0;
            if (remaining == 0) return checkEndOfInput();
            int count = in.read(buffer, offset, Math.min(remaining, length));
            if (count > 0) remaining -= count;
            return count;
        }

        private int checkEndOfInput() throws IOException {
            if (in.read() < 0) return -1;
            throw new IOException("NZB is larger than 16 MiB");
        }

        @Override public void close() {
            // SAX implementations may close their input.
        }
    }

    private static final class Handler extends DefaultHandler {
        final List<Entry> files = new ArrayList<>();
        final Map<Integer, String> parts = new TreeMap<>();
        final StringBuilder segment = new StringBuilder();
        String namespace;
        String filename;
        long bytes;
        int depth;
        int number;
        int segmentCount;
        boolean inSegments;

        @Override public void startElement(String uri, String local, String qualified,
                Attributes attributes) throws SAXException {
            depth++;
            if (depth > 32) throw new SAXException("NZB XML nests too deeply");
            if (number != 0) throw new SAXException("Unexpected markup inside a segment");
            if (depth == 1) {
                if (!"nzb".equals(local) || !(uri.isEmpty() || NAMESPACE.equals(uri))) {
                    throw new SAXException("Expected an NZB document");
                }
                namespace = uri;
            } else if (!uri.equals(namespace)) {
                return;
            } else if (depth == 2 && "file".equals(local)) {
                if (files.size() == MAX_FILES) throw new SAXException("NZB contains too many files");
                filename = filename(attributes.getValue("subject"), files.size() + 1);
                parts.clear();
                bytes = 0;
            } else if (depth == 3 && filename != null && "segments".equals(local)) {
                inSegments = true;
            } else if (depth == 4 && inSegments && "segment".equals(local)) {
                startSegment(attributes);
            }
        }

        private void startSegment(Attributes attributes) throws SAXException {
            if (++segmentCount > MAX_SEGMENTS) {
                throw new SAXException("NZB contains too many segments");
            }
            try {
                number = Integer.parseInt(attributes.getValue("number"));
                long size = Long.parseLong(attributes.getValue("bytes"));
                if (number < 1 || size < 0 || bytes > Long.MAX_VALUE - size) {
                    throw new NumberFormatException();
                }
                bytes += size;
            } catch (NumberFormatException e) {
                throw new SAXException("Invalid segment size or number");
            }
            segment.setLength(0);
        }

        @Override public void characters(char[] buffer, int offset, int length) throws SAXException {
            if (number == 0) return;
            if (length > MAX_ID_LENGTH + 64 - segment.length()) {
                throw new SAXException("NZB message ID is too long");
            }
            segment.append(buffer, offset, length);
        }

        @Override public void skippedEntity(String name) throws SAXException {
            if (number != 0) throw new SAXException("Unresolved entity in NZB message ID");
        }

        @Override public void endElement(String uri, String local, String qualified)
                throws SAXException {
            if (namespace.equals(uri)) {
                if (depth == 4 && number != 0) {
                    finishSegment();
                } else if (depth == 3 && "segments".equals(local)) {
                    inSegments = false;
                } else if (depth == 2 && filename != null && "file".equals(local)) {
                    finishFile();
                }
            }
            depth--;
        }

        private void finishSegment() throws SAXException {
            String id = segment.toString().trim();
            if (id.startsWith("<") && id.endsWith(">")) {
                id = id.substring(1, id.length() - 1);
            }
            if (id.isEmpty() || id.length() > MAX_ID_LENGTH) {
                throw new SAXException("Invalid NZB message ID");
            }
            for (int i = 0; i < id.length(); i++) {
                char ch = id.charAt(i);
                if (ch < 33 || ch > 126 || ch == '<' || ch == '>') {
                    throw new SAXException("Invalid NZB message ID");
                }
            }
            if (parts.put(number, id) != null) {
                throw new SAXException("NZB contains a duplicate segment number");
            }
            number = 0;
        }

        private void finishFile() throws SAXException {
            if (parts.isEmpty()) throw new SAXException("An NZB file has no segments");
            List<String> ids = new ArrayList<>(parts.size());
            for (Map.Entry<Integer, String> part : parts.entrySet()) {
                if (part.getKey() != ids.size() + 1) {
                    throw new SAXException("An NZB file has missing segment numbers");
                }
                ids.add(part.getValue());
            }
            files.add(new Entry(filename, bytes, ids));
            filename = null;
        }
    }

    private static String filename(String subject, int index) {
        String fallback = "file-" + index;
        if (subject == null) return fallback;
        int quote = subject.indexOf('"');
        int quoteEnd = subject.indexOf('"', quote + 1);
        String candidate = quote >= 0 && quoteEnd > quote + 1
                ? subject.substring(quote + 1, quoteEnd) : subject;
        if (candidate == subject) {
            int marker = candidate.lastIndexOf(" yEnc");
            if (marker >= 0) candidate = candidate.substring(0, marker);
        }
        int slash = Math.max(candidate.lastIndexOf('/'), candidate.lastIndexOf('\\'));
        candidate = candidate.substring(slash + 1).trim();
        StringBuilder safe = new StringBuilder();
        for (int i = 0; i < candidate.length() && safe.length() < 80; i++) {
            char ch = candidate.charAt(i);
            if (ch == '.' && safe.length() == 0) continue;
            safe.append(Character.isISOControl(ch) || ":*?\"<>|".indexOf(ch) >= 0 ? '_' : ch);
        }
        if (safe.length() > 0 && Character.isHighSurrogate(safe.charAt(safe.length() - 1))) {
            safe.setLength(safe.length() - 1);
        }
        while (safe.length() > 0 && (safe.charAt(safe.length() - 1) == '.'
                || safe.charAt(safe.length() - 1) == ' ')) {
            safe.setLength(safe.length() - 1);
        }
        return safe.length() == 0 ? fallback : safe.toString();
    }
}
