package org.newslazer.mobile;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Queue;
import java.util.zip.GZIPOutputStream;

public final class IndexerTest {
    private static final String HEADER = "<?xml version='1.0'?><rss version='2.0'"
            + " xmlns:newznab='http://www.newznab.com/DTD/2010/feeds/attributes/'>"
            + "<channel><title>Results</title>";
    private static final String FOOTER = "</channel></rss>";
    private static final String NZB = "<?xml version='1.0'?><nzb>"
            + "<file subject='&quot;archive.zip&quot;'><segments>"
            + "<segment number='1' bytes='123'>body@example.org</segment>"
            + "</segments></file></nzb>";

    public static void main(String[] args) throws Exception {
        searchAndFetch();
        rejectOffOriginAndDtd();
        preserveConfidentialErrors();
        System.out.println("Indexer tests passed.");
    }

    private static void searchAndFetch() throws Exception {
        Script server = new Script();
        String item = "<item><title>Example &amp; Sample</title><pubDate>Sat, 12 Dec 2026 12:00:00 GMT</pubDate>"
                + "<enclosure type='application/x-nzb' url='/getnzb/9?i=123&amp;r=abc' length='789'/>"
                + "<newznab:attr name='size' value='685'/></item>";
        String fallback = "<item><title>Fallback</title><guid>http://index.test/details/id2</guid>"
                + "<enclosure url='http://index.test/getnzb/id2'/></item>";
        server.add(Reply.gzip(HEADER + item + fallback + FOOTER));
        server.add(new Reply(302, "?token=abc", ""));
        server.add(Reply.gzip(NZB));
        server.add(new Reply(200, null, NZB));
        Indexer indexer = new Indexer("https://index.test", "abc& xyz", server);
        List<Indexer.Result> results = indexer.search("A&B Zürich");
        require(results.size() == 2, "Both items are downloadable");
        require("Example & Sample".equals(results.get(0).title), "XML character decoding");
        require(results.get(0).date.startsWith("Sat, 12 Dec"), "Published date");
        require(results.get(0).bytes == 685, "True release size precedes enclosure length");
        List<Nzb.Entry> files = indexer.fetch(results.get(0));
        require(files.get(0).name.equals("archive.zip") && files.get(0).segments.size() == 1, "Parse NZB into download entries");
        require(indexer.fetch(results.get(1)).size() == 1, "API fallback");
        require(server.requests.equals(Arrays.asList(
            "https://index.test/api?t=search&o=xml&limit=100&q=A%26B+Z%C3%BCrich&apikey=abc%26+xyz",
            "https://index.test/getnzb/9?i=123&r=abc",
            "https://index.test/getnzb/9?token=abc",
            "https://index.test/api?t=get&id=id2&apikey=abc%26+xyz")), "Search and download request protocol");
    }

    private static void rejectOffOriginAndDtd() throws Exception {
        Script server = new Script();
        server.add(new Reply(302, "https://outside.test/download", ""));
        Indexer indexer = new Indexer("https://index.test/api", "secret", server);
        fails(() -> indexer.search("hello"), "redirected outside");
        require(server.requests.size() == 1, "Unsafe redirect did not send a request");
        server.add(new Reply(200, null, HEADER
                + "<item><title>Invalid link</title><enclosure url='//outside.test/file.nzb'/></item>" + FOOTER));
        require(indexer.search("hello").isEmpty(), "Use only permitted result links");
        server.add(new Reply(200, null, "<!DOCTYPE rss [<!ENTITY token 'private'>]>"
                + HEADER.substring(HEADER.indexOf("<rss"))
                + "<item><title>&token;</title><guid>test</guid></item>" + FOOTER));
        fails(() -> indexer.search("hello"), "valid Newznab search feed");
        fails(() -> new Indexer("http://index.test/api", "secret", server), "HTTPS");
        fails(() -> new Indexer("https://name:secret@index.test/api", "secret", server), "HTTPS");
        fails(() -> new Indexer("https://index.test/api?apikey=secret", "secret", server), "HTTPS");
    }

    private static void preserveConfidentialErrors() throws Exception {
        Script server = new Script();
        server.add(new Reply(200, null, "<error code='100' description='API key secret invalid'/>"));
        Indexer indexer = new Indexer("https://index.test/api", "secret", server);
        fails(() -> indexer.search("hello"), "rejected the API key");
        server.add(new Reply(429, null, ""));
        fails(() -> indexer.search("hello"), "rate limiting");
        Indexer unreachable = new Indexer("https://index.test/api", "secret", uri -> {
            throw new IOException("Network error " + uri);
        });
        fails(() -> unreachable.search("hello"), "Could not read the indexer response");
    }

    private interface Checked {
        void run() throws IOException;
    }

    private static void fails(Checked call, String expected) throws Exception {
        try {
            call.run();
            throw new AssertionError("Expected IOException");
        } catch (IOException e) {
            require(e.getMessage().contains(expected), "Wrong error " + e.getMessage());
            require(!e.getMessage().contains("secret") && e.getCause() == null, "Credentials exposed in error");
        }
    }

    private static void require(boolean value, String test) {
        if (!value) throw new AssertionError(test);
    }

    private static final class Script implements Indexer.ConnectionFactory {
        private final Queue<Reply> script = new ArrayDeque<>();
        private final List<String> requests = new ArrayList<>();

        void add(Reply reply) {
            script.add(reply);
        }

        @Override public HttpURLConnection open(URI uri) throws IOException {
            requests.add(uri.toString());
            return new Fixture(uri.toURL(), script.remove());
        }
    }

    private static final class Reply {
        private final int status;
        private final String location;
        private byte[] body;
        private boolean encoded;

        Reply(int status, String location, String body) {
            this.status = status;
            this.location = location;
            this.body = body.getBytes(StandardCharsets.UTF_8);
        }

        static Reply gzip(String xml) throws IOException {
            Reply reply = new Reply(200, null, xml);
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            try (GZIPOutputStream gzip = new GZIPOutputStream(bytes)) {
                gzip.write(reply.body);
            }
            reply.body = bytes.toByteArray();
            reply.encoded = true;
            return reply;
        }
    }

    private static final class Fixture extends HttpURLConnection {
        private final Reply reply;

        Fixture(URL endpoint, Reply reply) {
            super(endpoint);
            this.reply = reply;
        }
        @Override public int getResponseCode() { return reply.status; }
        @Override public String getHeaderField(String name) { return "Location".equals(name) ? reply.location : null; }
        @Override public String getContentEncoding() { return reply.encoded ? "gzip" : null; }
        @Override public InputStream getInputStream() { return new ByteArrayInputStream(reply.body); }
        @Override public void connect() {}
        @Override public void disconnect() {}
        @Override public boolean usingProxy() { return false; }
    }
}
