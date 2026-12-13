package org.newslazer.mobile;

import java.io.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.nio.charset.StandardCharsets;
import javax.net.ssl.SSLSocket;

/** NewsLazer 3.8.9 catalog. The destination is fixed independently of the NNTP settings. */
final class Catalog {
    interface Transport extends Closeable {
        byte[] exchange(byte[] request) throws IOException;
        default InputStream exchangeStream(byte[] request) throws IOException {
            return new ByteArrayInputStream(exchange(request));
        }
    }
    interface Connect { Transport open() throws IOException; }
    private static final long CACHE_TTL_NANOS = TimeUnit.MINUTES.toNanos(2);
    private static final int MAX_CACHE_ITEMS = 12;
    private static final int MAX_CACHE_BYTES = 4 * 1024 * 1024;

    private final Map<String, Cached<List<CatalogXml.Result>>> pages = new LinkedHashMap<>(16, .75f, true);
    private final Map<String, Cached<List<Nzb.Entry>>> releases = new LinkedHashMap<>(16, .75f, true);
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
                @Override public InputStream exchangeStream(byte[] request) throws IOException {
                    CatalogFrames.write(socket.getOutputStream(), request, true);
                    return CatalogFrames.open(socket.getInputStream());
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

    boolean usesAccount(String user, String secret) {
        return username.equals(user) && password.equals(secret);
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
                + " version=\"0.6.0\"><key>NL</key>" + login + "</header><body>" + body + "</body></request>";
        return xml.getBytes(StandardCharsets.UTF_8);
    }

    private List<CatalogXml.Result> fetch(String body) throws IOException {
        String session = UUID.randomUUID().toString();
        try (Transport transport = connect.open()) {
            try (InputStream login = transport.exchangeStream(request(session, 1, "<login><settings/></login>"))) {
                CatalogXml.requireLogin(login);
            }
            if (NetworkJob.cancelled()) throw new InterruptedIOException("Search cancelled.");
            try (InputStream response = transport.exchangeStream(request(session, 2, body))) {
                return CatalogXml.parse(response);
            }
        }
    }

    List<CatalogXml.Result> search(String text, int page) throws IOException {
        String term = text.trim();
        if (term.isEmpty() || term.length() > 200 || page < 0)
            throw new IOException("Enter a search term of 1 to 200 characters.");
        String body = "<groups hits=\"true\" page=\"" + page
                + "\" per-page=\"100\"><restrictions/><searchterm>" + escape(term) + "</searchterm></groups>";
        List<CatalogXml.Result> cached = cached(pages, body);
        if (cached != null) return cached;
        List<CatalogXml.Result> found = Collections.unmodifiableList(fetch(body));
        long estimatedBytes = 0;
        for (CatalogXml.Result result : found) {
            estimatedBytes += 280L + 2L * (result.id.length() + result.title.length() + result.date.length()
                    + result.index.length() + result.scope.length() + result.num.length());
            estimatedBytes += estimatedEntryBytes(result.entries);
            if (estimatedBytes > MAX_CACHE_BYTES) break;
        }
        remember(pages, body, found, estimatedBytes);
        return found;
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
        List<Nzb.Entry> cached = cached(releases, body);
        if (cached != null) return cached;
        List<CatalogXml.Result> details = fetch(body);
        if (details.size() != 1) throw new IOException("Release details unavailable.");
        CatalogXml.Result detail = details.get(0);
        if (!detail.id.equals(release.id) || !detail.index.equals(release.index)
                || !detail.scope.equals(release.scope) || !detail.num.equals(release.num)
                || detail.entries.isEmpty())
            throw new IOException("No complete files for this release.");
        remember(releases, body, detail.entries, estimatedEntryBytes(detail.entries));
        return detail.entries;
    }

    private static long estimatedEntryBytes(List<Nzb.Entry> entries) {
        long total = 0;
        for (Nzb.Entry entry : entries) {
            total += 100L + 2L * entry.name.length();
            for (String id : entry.segments) total += 48L + 2L * id.length();
            if (total > MAX_CACHE_BYTES) break;
        }
        return total;
    }

    private static <T> T cached(Map<String, Cached<T>> entries, String key) {
        Cached<T> hit = entries.get(key);
        if (hit == null) return null;
        if (System.nanoTime() - hit.at < CACHE_TTL_NANOS) return hit.value;
        entries.remove(key);
        return null;
    }

    private static <T> void remember(Map<String, Cached<T>> entries, String key, T value, long estimatedBytes) {
        if (estimatedBytes > MAX_CACHE_BYTES || NetworkJob.cancelled()) return;
        entries.put(key, new Cached<>(value, estimatedBytes));
        long size = 0;
        for (Cached<T> entry : entries.values()) size += entry.estimatedBytes;
        while (entries.size() > MAX_CACHE_ITEMS || size > MAX_CACHE_BYTES)
            size -= entries.remove(entries.keySet().iterator().next()).estimatedBytes;
    }

    private static final class Cached<T> {
        final long at = System.nanoTime();
        final T value;
        final long estimatedBytes;

        Cached(T value, long estimatedBytes) {
            this.value = value;
            this.estimatedBytes = estimatedBytes;
        }
    }
}
