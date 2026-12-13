package org.newslazer.mobile;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.PushbackInputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.zip.GZIPInputStream;
import javax.xml.parsers.ParserConfigurationException;
import javax.xml.parsers.SAXParserFactory;
import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.XMLReader;
import org.xml.sax.ext.DefaultHandler2;

/** One Newznab indexer, using only HTTPS requests to the configured origin. */
public final class Indexer {
    private static final int MAX_RESULTS = 100;
    private static final int MAX_FEED_BYTES = 4 * 1024 * 1024;
    private static final int MAX_NZB_BYTES = 16 * 1024 * 1024;
    private static final int MAX_FIELD = 4096;

    private final URI endpoint;
    private final String key;
    private final ConnectionFactory connections;

    public Indexer(String apiUrl, String apiKey) throws IOException {
        this(apiUrl, apiKey, uri -> (HttpURLConnection) uri.toURL().openConnection());
    }

    // Package-private so protocol tests can provide deterministic responses.
    Indexer(String apiUrl, String apiKey, ConnectionFactory connections) throws IOException {
        URI supplied = uri(apiUrl == null ? "" : apiUrl.trim());
        if (!isHttps(supplied) || supplied.getRawQuery() != null) {
            throw new IOException("Enter an HTTPS Newznab API URL without a query string.");
        }
        endpoint = supplied.getPath().isEmpty() || "/".equals(supplied.getPath())
                ? supplied.resolve("/api") : supplied;
        key = apiKey == null ? "" : apiKey.trim();
        if (key.length() > 1024) throw new IOException("The indexer API key is too long.");
        this.connections = connections;
    }

    public List<Result> search(String query) throws IOException {
        String term = query == null ? "" : query.trim();
        if (term.isEmpty() || term.length() > 250) {
            throw new IOException("Enter a search term of 1 to 250 characters.");
        }
        URI url = api("t=search&o=xml&limit=" + MAX_RESULTS + "&q=" + encode(term));
        return request(url, MAX_FEED_BYTES, this::parseFeed);
    }

    public List<Nzb.Entry> fetch(Result result) throws IOException {
        if (result == null || !endpoint.equals(result.endpoint)) {
            throw new IOException("Search this indexer again to download a result.");
        }
        return request(result.download, MAX_NZB_BYTES, input -> {
            try {
                return Nzb.parse(input);
            } catch (IOException e) {
                if (e instanceof InterruptedIOException) throw e;
                // The server can include credentials in a malformed response.
                throw new IndexerFailure("The indexer did not return a valid NZB for this result.");
            }
        });
    }

    public static final class Result {
        public final String title;
        public final String date;
        /** Release size in bytes, or zero when absent. */
        public final long bytes;
        private final URI endpoint;
        private final URI download;

        Result(String title, String date, long bytes, URI endpoint, URI download) {
            this.title = title;
            this.date = date;
            this.bytes = bytes;
            this.endpoint = endpoint;
            this.download = download;
        }
    }

    interface ConnectionFactory {
        HttpURLConnection open(URI uri) throws IOException;
    }

    private interface Decode<T> {
        T decode(InputStream input) throws IOException;
    }

    private <T> T request(URI url, int maxBytes, Decode<T> decoder) throws IOException {
        try {
            for (int redirects = 0; redirects < 5; redirects++) {
                checkInterrupted();
                HttpURLConnection connection = connections.open(url);
                try {
                    NetworkJob.track(connection::disconnect);
                    connection.setConnectTimeout(15000);
                    connection.setReadTimeout(20000);
                    connection.setInstanceFollowRedirects(false);
                    connection.setUseCaches(false);
                    connection.setRequestProperty("Accept-Encoding", "gzip");
                    connection.setRequestProperty("User-Agent", "NewsLazer-Mobile");
                    int status = connection.getResponseCode();
                    if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                        URI redirected = sameOriginLink(url, connection.getHeaderField("Location"));
                        if (redirected == null) {
                            throw new IndexerFailure("The indexer redirected outside its configured HTTPS origin.");
                        }
                        url = redirected;
                        continue;
                    }
                    if (status != 200) throw responseError(status);
                    try (InputStream raw = connection.getInputStream()) {
                        InputStream bounded = new LimitedInput(raw, maxBytes);
                        if ("gzip".equalsIgnoreCase(connection.getContentEncoding())) {
                            try (InputStream expanded = new GZIPInputStream(bounded)) {
                                return decoder.decode(new LimitedInput(expanded, maxBytes));
                            }
                        }
                        try (PushbackInputStream sniff = new PushbackInputStream(bounded, 2)) {
                            int first = sniff.read();
                            int second = sniff.read();
                            if (second != -1) sniff.unread(second);
                            if (first != -1) sniff.unread(first);
                            if (first == 0x1f && second == 0x8b) {
                                try (InputStream expanded = new GZIPInputStream(sniff)) {
                                    return decoder.decode(new LimitedInput(expanded, maxBytes));
                                }
                            }
                            return decoder.decode(sniff);
                        }
                    }
                } finally {
                    connection.disconnect();
                }
            }
            throw new IndexerFailure("The indexer returned too many redirects.");
        } catch (IndexerFailure e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            // HTTP and XML parser exceptions can contain an authenticated URL.
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Indexer request cancelled.");
            throw new IOException("Could not read the indexer response. Check the URL, API key and network.");
        }
    }

    private List<Result> parseFeed(InputStream input) throws IOException {
        Feed handler = new Feed();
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
        } catch (SAXException | ParserConfigurationException e) {
            throw new IndexerFailure("The indexer did not return a valid Newznab search feed.");
        }
        if (handler.error) throw new IndexerFailure(handler.errorMessage);
        if (!handler.channel) {
            throw new IndexerFailure("The indexer did not return a valid Newznab search feed.");
        }
        return Collections.unmodifiableList(handler.results);
    }

    private final class Feed extends DefaultHandler2 {
        private final List<Result> results = new ArrayList<>();
        private final StringBuilder field = new StringBuilder();
        private int depth;
        private boolean rss;
        private boolean channel;
        private boolean inChannel;
        private boolean error;
        private String errorMessage;
        private boolean item;
        private boolean oversized;
        private String capturing;
        private String title;
        private String date;
        private String guid;
        private String link;
        private String enclosure;
        private long bytes;
        private long enclosureBytes;

        @Override public void startDTD(String name, String publicId, String systemId) throws SAXException {
            throw new SAXException("Search feeds must not include a document type declaration.");
        }

        @Override public InputSource resolveEntity(String name, String publicId, String baseURI, String systemId)
                throws SAXException {
            throw new SAXException("Search feeds must not resolve external entities.");
        }

        @Override public void startElement(String namespace, String name, String qName, Attributes attrs)
                throws SAXException {
            depth++;
            if (depth > 32) throw new SAXException("The search feed is nested too deeply.");
            if (depth == 1) {
                rss = "rss".equals(name);
                if ("error".equals(name)) {
                    error = true;
                    errorMessage = apiError(attrs.getValue("code"));
                }
            } else if (depth == 2 && rss && "channel".equals(name)) {
                channel = true;
                inChannel = true;
            } else if (depth == 3 && inChannel && "item".equals(name) && results.size() < MAX_RESULTS) {
                item = true;
                title = date = guid = link = enclosure = "";
                bytes = enclosureBytes = 0;
            } else if (depth == 4 && item) {
                switch (name) {
                    case "title":
                    case "pubDate":
                    case "guid":
                    case "link":
                        capturing = name;
                        field.setLength(0);
                        oversized = false;
                        break;
                    case "enclosure":
                        String mime = attrs.getValue("type");
                        if (mime == null || mime.toLowerCase(Locale.ROOT).contains("nzb")
                                || "application/octet-stream".equalsIgnoreCase(mime)) {
                            String target = attrs.getValue("url");
                            if (target != null && target.length() <= MAX_FIELD) enclosure = target;
                            enclosureBytes = positiveLong(attrs.getValue("length"));
                        }
                        break;
                    case "attr":
                        if ("size".equals(attrs.getValue("name"))) bytes = positiveLong(attrs.getValue("value"));
                        break;
                    default:
                        break;
                }
            }
        }

        @Override public void characters(char[] ch, int start, int count) {
            if (capturing != null && !oversized) {
                if (field.length() + count > MAX_FIELD) oversized = true;
                else field.append(ch, start, count);
            }
        }

        @Override public void endElement(String namespace, String name, String qName) throws SAXException {
            if (depth == 2) {
                inChannel = false;
            } else if (depth == 4 && capturing != null) {
                String value = oversized ? "" : field.toString().trim();
                switch (capturing) {
                    case "title": title = value; break;
                    case "pubDate": date = value; break;
                    case "guid": guid = value; break;
                    case "link": link = value; break;
                    default: break;
                }
                capturing = null;
            } else if (depth == 3 && item) {
                item = false;
                try {
                    URI target = sameOriginLink(endpoint, enclosure);
                    if (target == null) {
                        URI possible = sameOriginLink(endpoint, link);
                        if (possible != null && looksLikeDownload(possible)) target = possible;
                    }
                    if (target == null) {
                        String id = guidId(guid);
                        if (id != null) target = api("t=get&id=" + encode(id));
                    }
                    if (target != null && !title.isEmpty()) {
                        results.add(new Result(display(title, 500), display(date, 128),
                                bytes > 0 ? bytes : enclosureBytes, endpoint, target));
                    }
                } catch (IOException e) {
                    throw new SAXException("Could not read this indexer result.");
                }
            }
            depth--;
        }
    }

    private String display(String value, int limit) {
        String clean = (key.isEmpty() ? value : value.replace(key, "[redacted]")).replaceAll("\\p{Cntrl}", " ");
        return clean.length() <= limit ? clean : clean.substring(0, limit);
    }

    private URI api(String parameters) throws IOException {
        return URI.create(endpoint.toASCIIString() + "?" + parameters
                + (key.isEmpty() ? "" : "&apikey=" + encode(key)));
    }

    private static String encode(String input) throws IOException {
        return URLEncoder.encode(input, "UTF-8");
    }

    private URI sameOriginLink(URI base, String link) {
        if (link == null || link.trim().isEmpty() || link.length() > MAX_FIELD) return null;
        URI value = uri(link.trim());
        if (value == null) return null;
        // Some installations announce an HTTP URL despite serving their API over HTTPS.
        // Never upgrade or accept an HTTP redirect. An item with a GUID can use t=get.
        URI resolved;
        if (link.trim().startsWith("?")) {
            String baseWithoutQuery = base.toASCIIString().split("\\?", 2)[0];
            resolved = uri(baseWithoutQuery + value);
        } else {
            resolved = base.resolve(value);
        }
        return isHttps(resolved)
                && endpoint.getHost().equalsIgnoreCase(resolved.getHost())
                && effectivePort(endpoint) == effectivePort(resolved) ? resolved : null;
    }

    private static boolean looksLikeDownload(URI candidate) {
        String path = candidate.getPath().toLowerCase(Locale.ROOT);
        String query = candidate.getRawQuery();
        return path.contains("/getnzb") || path.contains("/nzb/") || path.endsWith(".nzb")
                || path.endsWith(".nzb.gz") || path.endsWith("/download")
                || (query != null && query.matches("(?:^|.*&)t=get(?:&.*|$)"));
    }

    private static String guidId(String guid) {
        if (guid.matches("[A-Za-z0-9._-]{1,200}")) return guid;
        URI details = uri(guid);
        if (details != null && details.getPath() != null && details.getPath().contains("/details/")) {
            String id = details.getPath().substring(details.getPath().lastIndexOf('/') + 1);
            if (id.matches("[A-Za-z0-9._-]{1,200}")) return id;
        }
        return null;
    }

    private static URI uri(String input) {
        try {
            return new URI(input);
        } catch (URISyntaxException e) {
            return null;
        }
    }

    private static boolean isHttps(URI value) {
        return value != null && "https".equalsIgnoreCase(value.getScheme()) && value.getHost() != null
                && value.getRawUserInfo() == null && value.getFragment() == null
                && value.getPort() != 0 && value.getPort() <= 65535;
    }

    private static int effectivePort(URI value) {
        return value.getPort() == -1 ? 443 : value.getPort();
    }

    private static long positiveLong(String value) {
        if (value == null) return 0;
        try {
            return Math.max(0, Long.parseLong(value));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String apiError(String code) {
        if ("100".equals(code) || "101".equals(code) || "102".equals(code)) {
            return "The indexer rejected the API key or account.";
        }
        if ("500".equals(code)) return "The indexer reported an API limit.";
        return "The indexer refused the search request.";
    }

    private static IndexerFailure responseError(int status) {
        if (status == 401 || status == 403) {
            return new IndexerFailure("The indexer rejected the API key or account.");
        }
        if (status == 429) return new IndexerFailure("The indexer is rate limiting requests.");
        return new IndexerFailure("The indexer returned HTTP " + status + ".");
    }

    private static void checkInterrupted() throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Indexer request cancelled.");
    }

    private static final class IndexerFailure extends IOException {
        private IndexerFailure(String message) { super(message); }
    }

    private static final class LimitedInput extends FilterInputStream {
        private int remaining;

        private LimitedInput(InputStream input, int limit) {
            super(input);
            remaining = limit;
        }

        @Override public int read() throws IOException {
            checkInterrupted();
            int read = in.read();
            if (read >= 0) used(1);
            return read;
        }

        @Override public int read(byte[] out, int start, int count) throws IOException {
            checkInterrupted();
            int read = in.read(out, start, Math.min(remaining + 1, count));
            if (read > 0) used(read);
            return read;
        }

        private void used(int bytes) throws IOException {
            remaining -= bytes;
            if (remaining < 0) throw new IndexerFailure("The indexer response exceeds the size limit.");
        }
    }
}
