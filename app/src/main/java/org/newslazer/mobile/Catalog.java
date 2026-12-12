package org.newslazer.mobile;

import java.io.*;
import java.util.*;
import java.nio.charset.StandardCharsets;
import javax.net.ssl.SSLSocket;

/** NewsLazer 3.8.9 catalog. The destination is fixed independently of the NNTP settings. */
final class Catalog {
    interface Transport extends Closeable {
        byte[] exchange(byte[] request) throws IOException;
    }
    interface Connect { Transport open() throws IOException; }
    private final String username, password;
    private final Connect connect;

    static boolean supports(String host) { return "news.eweka.nl".equalsIgnoreCase(host); }

    static Catalog forAccount(String host, String user, String secret, String fingerprint) throws IOException {
        if (!supports(host) || user.isEmpty() || secret.isEmpty())
            throw new IOException("Connect an Eweka account for global search.");
        return new Catalog(user, secret, () -> {
            SSLSocket socket = CatalogTls.connect(fingerprint);
            return new Transport() {
                public byte[] exchange(byte[] request) throws IOException {
                    CatalogFrames.write(socket.getOutputStream(), request, true);
                    return CatalogFrames.read(socket.getInputStream());
                }
                public void close() throws IOException { socket.close(); }
            };
        });
    }

    Catalog(String user, String secret, Connect connect) {
        username = user;
        password = secret;
        this.connect = connect;
    }

    private static String escape(String text) throws IOException {
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) < 32) throw new IOException("Unsupported control character in catalog request.");
        }
        return text.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;")
                .replace("\"","&quot;").replace("'","&apos;");
    }

    private byte[] request(String session, int id, String body) throws IOException {
        String login = "<login username=\"" + escape(username) + "\" password=\""
                + escape(password) + "\"/>";
        // Keep identifiers ephemeral. Do not copy the desktop installation's identifiers or inventory.
        String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><request id=\"" + id
                + "\" session-id=\"" + session + "\" install-id=\"" + session
                + "\" api-version=\"19\"><header language=\"en\" utc=\"true\" platform=\"android\""
                + " version=\"0.5.4\"><key>NL</key>" + login + "</header><body>" + body + "</body></request>";
        return xml.getBytes(StandardCharsets.UTF_8);
    }

    private List<CatalogXml.Result> fetch(String body) throws IOException {
        String session = UUID.randomUUID().toString();
        try (Transport transport = connect.open()) {
            CatalogXml.requireLogin(transport.exchange(request(session, 1, "<login><settings/></login>")));
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Search cancelled.");
            return CatalogXml.parse(transport.exchange(request(session, 2, body)));
        }
    }

    List<CatalogXml.Result> search(String text, int page) throws IOException {
        String term = text.trim();
        if (term.isEmpty() || term.length() > 200 || page < 0)
            throw new IOException("Enter a search term of 1 to 200 characters.");
        return fetch("<groups hits=\"true\" page=\"" + page
                + "\" per-page=\"100\"><restrictions/><searchterm>" + escape(term) + "</searchterm></groups>");
    }

    List<Nzb.Entry> open(CatalogXml.Result release) throws IOException {
        if (!release.entries.isEmpty()) return release.entries;
        if (release.id.isEmpty()) throw new IOException("This release has no catalog ID.");
        String body;
        if (release.index.isEmpty() && release.scope.isEmpty()) {
            body = "<group complete=\"true\" group-id=\"" + escape(release.id) + "\"/>";
        } else {
            body = "<group complete=\"true\"><id index=\"" + escape(release.index)
                    + "\" scope=\"" + escape(release.scope) + "\" item=\"" + escape(release.id) + "\""
                    + (release.num.isEmpty() || release.num.startsWith("-") ? "" : " num=\"" + escape(release.num) + "\"")
                    + "/></group>";
        }
        List<CatalogXml.Result> details = fetch(body);
        if (details.size() != 1) throw new IOException("Release details unavailable.");
        CatalogXml.Result detail = details.get(0);
        if (!detail.id.equals(release.id) || !detail.index.equals(release.index)
                || !detail.scope.equals(release.scope) || !detail.num.equals(release.num)
                || detail.entries.isEmpty())
            throw new IOException("No complete files for this release.");
        return detail.entries;
    }
}
