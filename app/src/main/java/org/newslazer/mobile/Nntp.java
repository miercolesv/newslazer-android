package org.newslazer.mobile;

import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/** A blocking NNTP reader. Keep each connection on a single worker thread. */
public final class Nntp implements Closeable {
    private static final int CONNECT_TIMEOUT_MS = 15_000;
    private static final int READ_TIMEOUT_MS = 20_000;
    private static final int MAX_LINE_BYTES = 64 * 1024;
    private static final int MAX_GROUP_RESULTS = 250;
    private static final int MAX_GROUP_LIST_BYTES = 64 * 1024 * 1024;
    private static final int MAX_OVERVIEW_BYTES = 8 * 1024 * 1024;
    private static final int MAX_ARTICLES = 2000;
    private static final int MAX_TEXT_BYTES = 2 * 1024 * 1024;
    private static final int MAX_BINARY_BYTES = 32 * 1024 * 1024;

    private Closeable connection;
    private LineReader input;
    private OutputStream output;
    interface Reconnect { Nntp open() throws IOException; }
    private Reconnect reconnect;
    private boolean preferXover;
    private String overviewStatus = "No overview command sent";
    String overviewStatus() { return overviewStatus; }
    private String selectedGroup;
    private volatile boolean closed;

    boolean isClosed() { return closed; }

    public Nntp(String host, int port, String user, String password) throws IOException {
        this(connectTls(host, port), user, password);
        reconnect = () -> {
            try { Thread.sleep(2000); }
            catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException();
            }
            return new Nntp(host, port, user, password);
        };
    }

    private Nntp(SSLSocket socket, String user, String password) throws IOException {
        this(socket, getInput(socket), getOutput(socket), user, password);
    }

    // Test transport for scripted NNTP responses.
    Nntp(Closeable connection, InputStream input, OutputStream output, String user, String password)
            throws IOException {
        this.connection = connection;
        this.input = new LineReader(input);
        this.output = new BufferedOutputStream(output);
        try {
            Response greeting = response();
            if (greeting.code != 200 && greeting.code != 201) {
                throw rejected("Connection", greeting);
            }
            if (user != null && !user.isEmpty()) {
                validateCredential(user);
                validateCredential(password);
                Response auth = command("AUTHINFO USER " + user);
                if (auth.code == 381) {
                    if (password == null || password.isEmpty()) {
                        throw new IOException("The server requires a password.");
                    }
                    auth = command("AUTHINFO PASS " + password);
                }
                require("Sign-in", auth, 281);
            }
        } catch (IOException failure) {
            closeAfterFailure(failure);
            throw failure;
        }
    }

    private static SSLSocket connectTls(String host, int port) throws IOException {
        checkInterrupted();
        if (host == null || host.trim().isEmpty() || port < 1 || port > 65535) {
            throw new IOException("Enter a server hostname and a port between 1 and 65535.");
        }
        String hostname = host.trim();
        Socket transport = new Socket();
        try {
            NetworkJob.track(transport);
            transport.connect(new InetSocketAddress(hostname, port), CONNECT_TIMEOUT_MS);
            checkInterrupted();
            transport.setSoTimeout(READ_TIMEOUT_MS);
            SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
            SSLSocket tls = (SSLSocket) factory.createSocket(transport, hostname, port, true);
            NetworkJob.track(tls);
            tls.setSoTimeout(READ_TIMEOUT_MS);
            SSLParameters parameters = tls.getSSLParameters();
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            tls.setSSLParameters(parameters);
            tls.startHandshake();
            return tls;
        } catch (IOException | RuntimeException failure) {
            try {
                transport.close();
            } catch (IOException closing) {
                failure.addSuppressed(closing);
            }
            throw failure;
        }
    }

    private static InputStream getInput(SSLSocket socket) throws IOException {
        try {
            return socket.getInputStream();
        } catch (IOException failure) {
            closeSocketOnFailure(socket, failure);
            throw failure;
        }
    }

    private static OutputStream getOutput(SSLSocket socket) throws IOException {
        try {
            return socket.getOutputStream();
        } catch (IOException failure) {
            closeSocketOnFailure(socket, failure);
            throw failure;
        }
    }

    private static void closeSocketOnFailure(SSLSocket socket, IOException failure) {
        try {
            socket.close();
        } catch (IOException closing) {
            failure.addSuppressed(closing);
        }
    }

    public List<String> groups(String query) throws IOException {
        String filter = query == null ? "" : query.trim().toLowerCase(Locale.ROOT)
                .replaceAll("[ \\t]*\\.[ \\t]*", ".");
        Response reply;
        if (filter.matches("[a-z0-9.]{1,120}")) {
            reply = command("LIST ACTIVE *" + filter + "*");
            if (unsupported(reply)) {
                reply = command("LIST ACTIVE");
            }
        } else {
            reply = command("LIST ACTIVE");
        }
        if (unsupported(reply)) {
            reply = command("LIST");
        }
        require("List newsgroups", reply, 215);
        List<String> result = new ArrayList<>();
        readBlock(MAX_GROUP_LIST_BYTES, (line, start, length) -> {
            if (result.size() >= MAX_GROUP_RESULTS) {
                return;
            }
            String row = new String(line, start, length, StandardCharsets.US_ASCII);
            int space = row.indexOf(' ');
            if (space > 0) {
                String name = row.substring(0, space);
                if (isToken(name) && name.toLowerCase(Locale.ROOT).contains(filter)) {
                    result.add(name);
                }
            }
        });
        return result;
    }

    public List<Article> articles(String group, int limit) throws IOException {
        return articles(group, limit, reconnect);
    }

    List<Article> articles(String group, int limit, Reconnect retry) throws IOException {
        return overview(group, limit, retry, true);
    }

    private List<Article> overview(String group, int limit, Reconnect retry, boolean allowFallback) throws IOException {
        if (limit <= 0) {
            throw new IOException("The article limit must be positive.");
        }
        validateToken(group, "newsgroup");
        Response selection = command("GROUP " + group);
        if (selection.code == 411) {
            throw new GroupUnavailableException();
        }
        require("Open newsgroup", selection, 211);
        selectedGroup = group;
        String[] parts = selection.line.split("\\s+");
        if (parts.length < 4) {
            throw new IOException("The server returned an invalid newsgroup range.");
        }
        long count = naturalNumber(parts[1]);
        long low = naturalNumber(parts[2]);
        long high = naturalNumber(parts[3]);
        List<Article> result = new ArrayList<>();
        if (count == 0 || high < low) {
            return result;
        }
        long first = Math.max(Math.max(1, low), high - Math.min(MAX_ARTICLES, limit) + 1);
        String range = first + "-" + high;
        String verb = preferXover ? "XOVER" : "OVER";
        overviewStatus = verb;
        Response reply = command(verb + " " + range);
        if (allowFallback && unsupported(reply)) {
            verb = preferXover ? "OVER" : "XOVER";
            overviewStatus += " unsupported, then " + verb;
            reply = command(verb + " " + range);
        } else if (reply.code == 400 && retry != null) {
            // A 400 terminates the current NNTP session. Re-select the group
            // and recompute its range on one fresh, authenticated connection.
            String previous = verb + " returned 400, reconnected with ";
            overviewStatus = verb + " returned 400, opening a new session";
            Nntp replacement = retry.open();
            connection = replacement.connection;
            input = replacement.input;
            output = replacement.output;
            closed = false;
            selectedGroup = null;
            preferXover = !preferXover;
            overviewStatus = "GROUP";
            try {
                return overview(group, limit, null, false);
            } finally {
                overviewStatus = previous + overviewStatus;
            }
        }
        if (reply.code == 420 || reply.code == 423) {
            return result;
        }
        require("Read article headers", reply, 224);
        readBlock(MAX_OVERVIEW_BYTES, (line, start, length) -> {
            String[] fields = decodeText(line, start, length).split("\\t", 7);
            if (fields.length < 4 || result.size() >= Math.min(MAX_ARTICLES, limit)) {
                return;
            }
            long number = naturalNumber(fields[0]);
            if (number >= first && number <= high) {
                result.add(new Article(number, fields[1], fields[2], fields[3],
                        fields.length > 4 ? fields[4] : "", fields.length > 5 ? fields[5] : ""));
            }
        });
        result.sort((left, right) -> Long.compare(right.number, left.number));
        return result;
    }

    public String body(String group, long number) throws IOException {
        validateToken(group, "newsgroup");
        if (number < 1) {
            throw new IOException("Invalid article number.");
        }
        if (!group.equals(selectedGroup)) {
            require("Open newsgroup", command("GROUP " + group), 211);
            selectedGroup = group;
        }
        require("Open article", command("BODY " + number), 222);
        StringBuilder text = new StringBuilder();
        readBlock(MAX_TEXT_BYTES, (line, start, length) -> text.append(decodeText(line, start, length)).append('\n'));
        return text.toString();
    }

    public void binary(String messageId, OutputStream out) throws IOException {
        if (messageId != null && messageId.startsWith("<") && messageId.endsWith(">")) {
            messageId = messageId.substring(1, messageId.length() - 1);
        }
        validateToken(messageId, "message ID");
        if (messageId.contains("<") || messageId.contains(">")) {
            throw new IOException("Invalid message ID.");
        }
        Response reply = command("BODY <" + messageId + ">");
        if (reply.code == 423 || reply.code == 430) {
            throw new ArticleUnavailableException(reply.code);
        }
        require("Read download segment", reply, 222);
        readBlock(MAX_BINARY_BYTES, (line, start, length) -> {
            // The borrowed line slice includes its original CRLF in the reader buffer.
            out.write(line, start, length + 2);
        });
    }

    private static boolean isToken(String value) {
        if (value == null || value.isEmpty() || value.length() > 998) {
            return false;
        }
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            if (character < 33 || character > 126) {
                return false;
            }
        }
        return true;
    }

    private static void validateToken(String value, String label) throws IOException {
        if (!isToken(value)) {
            throw new IOException("Invalid " + label + ".");
        }
    }

    private static void validateCredential(String value) throws IOException {
        if (value == null) {
            return;
        }
        for (int index = 0; index < value.length(); index++) {
            if (Character.isISOControl(value.charAt(index))) {
                throw new IOException("Sign-in fields contain invalid characters.");
            }
        }
    }

    private static long naturalNumber(String value) throws IOException {
        try {
            long number = Long.parseLong(value);
            if (number >= 0) {
                return number;
            }
        } catch (NumberFormatException ignored) {
            // Report one protocol error for all invalid numeric fields.
        }
        throw new IOException("The server returned an invalid article number.");
    }

    private Response command(String line) throws IOException {
        if (closed) {
            throw new IOException("The connection is closed.");
        }
        byte[] bytes = line.getBytes(StandardCharsets.UTF_8);
        if (bytes.length > 1022) {
            throw new IOException("The NNTP command is too long.");
        }
        try {
            checkInterrupted();
            output.write(bytes);
            output.write('\r');
            output.write('\n');
            output.flush();
            Response reply = response();
            if (reply.code == 400) {
                try { close(); } catch (IOException ignored) { /* retain server status */ }
            }
            return reply;
        } catch (IOException failure) {
            closeAfterFailure(failure);
            throw failure;
        }
    }

    private Response response() throws IOException {
        int length = input.next();
        String line = new String(input.buffer, input.lineStart, length, StandardCharsets.US_ASCII);
        if (!line.matches("[1-5][0-9]{2}(?: .*)?")) {
            throw new IOException("The server returned an invalid NNTP response.");
        }
        return new Response(Integer.parseInt(line.substring(0, 3)), line);
    }

    private static void require(String operation, Response response, int expected) throws IOException {
        if (response.code != expected) {
            throw rejected(operation, response);
        }
    }

    private static boolean unsupported(Response response) {
        return response.code == 500 || response.code == 501;
    }

    private static IOException rejected(String operation, Response response) {
        return new IOException(operation + " failed (NNTP " + response.code + ").");
    }

    // Keep read-ahead bytes with the connection, including across XOVER reconnects.
    private static final class LineReader {
        final InputStream source;
        final byte[] buffer = new byte[MAX_LINE_BYTES + 2];
        int start, end, lineStart;
        LineReader(InputStream source) { this.source = source; }

        // The returned slice is valid until the next call.
        int next() throws IOException {
            checkInterrupted();
            int scan = start;
            while (true) {
                while (scan < end) {
                    if (buffer[scan] == '\n') throw new IOException("The server sent an invalid NNTP line.");
                    if (buffer[scan] == '\r') {
                        if (scan + 1 == end) break;
                        if (buffer[scan+1] != '\n') throw new IOException("The server sent an invalid NNTP line ending.");
                        lineStart = start;
                        start = scan + 2;
                        return scan - lineStart;
                    }
                    scan++;
                }
                if (start != 0) {
                    System.arraycopy(buffer, start, buffer, 0, end - start);
                    end -= start;
                    scan -= start;
                    start = 0;
                }
                if (end == buffer.length) throw new IOException("The server sent an invalid NNTP line.");
                checkInterrupted();
                int n = source.read(buffer, end, buffer.length - end);
                if (n < 0) throw new EOFException("The server closed the connection.");
                end += n;
            }
        }
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("NNTP request cancelled.");
        }
    }

    private void readBlock(int limit, LineReceiver receiver) throws IOException {
        int consumed = 0;
        try {
            while (true) {
                int length = input.next();
                byte[] line = input.buffer;
                int start = input.lineStart;
                if (length == 1 && line[start] == '.') {
                    return;
                }
                consumed += length + 2;
                if (consumed > limit) {
                    throw new IOException("The server response exceeded the size limit.");
                }
                if (length > 1 && line[start] == '.' && line[start + 1] == '.') {
                    start++;
                    length--;
                }
                receiver.accept(line, start, length);
            }
        } catch (IOException failure) {
            closeAfterFailure(failure);
            throw failure;
        }
    }

    private static String decodeText(byte[] line, int start, int size) {
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(line, start, size))
                    .toString();
        } catch (CharacterCodingException ignored) {
            return new String(line, start, size, StandardCharsets.ISO_8859_1);
        }
    }

    private void closeAfterFailure(IOException failure) {
        try {
            close();
        } catch (IOException closing) {
            failure.addSuppressed(closing);
        }
    }

    @Override
    public synchronized void close() throws IOException {
        if (!closed) {
            closed = true;
            connection.close();
        }
    }

    private interface LineReceiver {
        void accept(byte[] line, int start, int length) throws IOException;
    }

    private static final class Response {
        final int code;
        final String line;

        Response(int code, String line) {
            this.code = code;
            this.line = line;
        }
    }

    public static final class GroupUnavailableException extends IOException {
        private static final long serialVersionUID = 1L;

        GroupUnavailableException() {
            super("Open newsgroup failed (NNTP 411).");
        }
    }

    public static final class ArticleUnavailableException extends IOException {
        private static final long serialVersionUID = 1L;

        ArticleUnavailableException(int code) {
            super("A download segment is unavailable (NNTP " + code + ").");
        }
    }

    public static final class Article {
        public final long number;
        public final String subject;
        public final String from;
        public final String date;
        public final String messageId;
        public final String references;

        Article(long number, String subject, String from, String date) {
            this(number, subject, from, date, "", "");
        }

        Article(long number, String subject, String from, String date, String messageId,
                String references) {
            this.number = number;
            this.subject = subject;
            this.from = from;
            this.date = date;
            this.messageId = messageId;
            this.references = references;
        }
    }
}
