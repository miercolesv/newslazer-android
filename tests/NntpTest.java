package org.newslazer.mobile;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

public final class NntpTest {
    public static void main(String[] args) throws IOException {
        browseAndDownload();
        reconnectOverview();
        searchActiveGroups();
        rejectCommandInjection();
        rejectTruncatedBody();
        rejectOversizedLine();
        binaryAcrossReaderBoundaries();
        hideRejectedCredentials();
        System.out.println("NNTP tests passed.");
    }

    private static void binaryAcrossReaderBoundaries() throws IOException {
        // A maximum-length line must survive compaction and a split CRLF.
        char[] chars = new char[64 * 1024];
        Arrays.fill(chars, 'A');
        String line = new String(chars);
        String replies = "200 Ready\r\n222 Body\r\n" + line + "\r\n..\r\n\r\n.\r\n"
                + "222 Body\r\nnext\r\n.\r\n";
        ByteArrayInputStream input = new ByteArrayInputStream(
                replies.getBytes(StandardCharsets.US_ASCII)) {
            @Override public synchronized int read(byte[] bytes, int offset, int length) {
                return super.read(bytes, offset, Math.min(37, length));
            }
        };
        try (Nntp client = new Nntp(() -> {}, input, new ByteArrayOutputStream(), "", "")) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            client.binary("first@local", out);
            equal(line + "\r\n.\r\n\r\n", out.toString("US-ASCII"));
            out.reset();
            client.binary("next@local", out);
            equal("next\r\n", out.toString("US-ASCII"));
        }
    }

    private static void reconnectOverview() throws IOException {
        Session first=new Session("200 Ready","211 60 1 60 alt.test","400 closing");
        Session second=new Session("200 Ready","381 password","281 accepted","211 61 1 61 alt.test",
            "224 overview","61\tsubject\tauthor\tdate",".","222 body","ok",".");
        try(Nntp client=first.connect(null,null)){
            List<Nntp.Article> rows=client.articles("alt.test",50,()->{
                equal(true,first.closed);
                return second.connect("test","fixture");
            });
            equal(61L,rows.get(0).number);
            equal("ok\n",client.body("alt.test",61));
            equal("OVER returned 400, reconnected with XOVER",client.overviewStatus());
        }
        equal(true,second.closed);
        equal("GROUP alt.test\r\nOVER 11-60\r\n",first.requests());
        equal("AUTHINFO USER test\r\nAUTHINFO PASS fixture\r\nGROUP alt.test\r\nXOVER 12-61\r\nBODY 61\r\n",second.requests());
        Session a=new Session("200 ready","211 1 1 1 alt.test","400 closed");
        Session b=new Session("200 ready","211 1 1 1 alt.test","400 closed");
        try(Nntp client=a.connect(null,null)){
            expectFailure(()->client.articles("alt.test",1,()->b.connect(null,null)),"NNTP 400");
            equal(true,b.closed);
        }
    }

    private static void browseAndDownload() throws IOException {
        Session session = new Session(
                "201 NNTP ready", "381 Password required", "281 Authenticated",
                "500 Unsupported", "500 Unsupported", "215 Active list follows",
                "alt.test 56 1 y", "comp.test 91 1 m", "comp.lang.java 8 1 y", ".",
                "211 56 1 56 alt.test", "500 Unsupported", "224 Overview follows",
                "55\tFirst\tAlice\tFriday\t<a@local>",
                "56\tCaf\u00e9\tBob\tSaturday\t<b@local>", ".",
                "222 Body follows", "..A leading dot", "", "R\u00e9sum\u00e9", ".",
                "222 Segment follows", "=ybegin line=128 size=3 name=file.bin", "..\u00ff\u0000",
                "=yend size=3", ".");
        try (Nntp client = session.connect("test", "secret")) {
            equal(Arrays.asList("alt.test", "comp.test"), client.groups("TEST"));
            List<Nntp.Article> articles = client.articles("alt.test", 2);
            equal(2, articles.size());
            equal(56L, articles.get(0).number);
            equal("Caf\u00e9", articles.get(0).subject);
            equal("Bob", articles.get(0).from);
            equal("Saturday", articles.get(0).date);
            equal(".A leading dot\n\nR\u00e9sum\u00e9\n", client.body("alt.test", 56));
            ByteArrayOutputStream binary = new ByteArrayOutputStream();
            client.binary("<bin@local>", binary);
            equal("=ybegin line=128 size=3 name=file.bin\r\n.\u00ff\u0000\r\n=yend size=3\r\n",
                    new String(binary.toByteArray(), StandardCharsets.ISO_8859_1));
        }
        equal("AUTHINFO USER test\r\nAUTHINFO PASS secret\r\nLIST ACTIVE *test*\r\nLIST ACTIVE\r\nLIST\r\n"
                + "GROUP alt.test\r\nOVER 55-56\r\nXOVER 55-56\r\nBODY 56\r\nBODY <bin@local>\r\n",
                session.requests());
        equal(true, session.closed);
    }

    private static void rejectCommandInjection() throws IOException {
        Session group = new Session("200 Ready");
        try (Nntp client = group.connect(null, null)) {
            expectFailure(() -> client.articles("alt.test\r\nLIST", 100), "Invalid newsgroup");
            expectFailure(() -> client.binary("test\r\nLIST", new ByteArrayOutputStream()),
                    "Invalid message ID");
        }
        equal("", group.requests());

        Session auth = new Session("200 Ready");
        expectFailure(() -> auth.connect("test", "secret\r\nLIST"), "invalid characters");
        equal("", auth.requests());
        equal(true, auth.closed);
    }

    private static void searchActiveGroups() throws IOException {
        Session session = new Session(
                "200 Ready", "215 Active list follows", "comp.lang.java 8 1 y", ".",
                "501 Unsupported argument", "215 Active list follows",
                "alt.test 56 1 y", "comp.test 91 1 m", "comp.lang.java 8 1 y", ".");
        try (Nntp client = session.connect(null, null)) {
            equal(Arrays.asList("comp.lang.java"), client.groups(" Lang . Java "));
            equal(Arrays.asList("alt.test", "comp.test"), client.groups("test"));
        }
        equal("LIST ACTIVE *lang.java*\r\nLIST ACTIVE *test*\r\nLIST ACTIVE\r\n", session.requests());
    }

    private static void rejectTruncatedBody() throws IOException {
        Session session = new Session("200 Ready", "222 Body follows", "..partial");
        try (Nntp client = session.connect(null, null)) {
            expectFailure(() -> client.binary("truncated@local", new ByteArrayOutputStream()),
                    "closed the connection");
            equal(true, session.closed);
        }
    }

    private static void rejectOversizedLine() throws IOException {
        char[] oversized = new char[64 * 1024 + 1];
        Arrays.fill(oversized, 'x');
        Session session = new Session("200 Ready", "215 List follows", new String(oversized), ".");
        try (Nntp client = session.connect(null, null)) {
            expectFailure(() -> client.groups(""), "invalid NNTP line");
            equal(true, session.closed);
        }
    }

    private static void hideRejectedCredentials() {
        Session session = new Session("200 Ready", "381 Password required", "481 secret");
        expectFailure(() -> session.connect("test", "secret"), "Sign-in failed (NNTP 481).");
        equal(true, session.closed);
    }

    private static void expectFailure(Operation operation, String message) {
        try {
            operation.run();
        } catch (IOException expected) {
            if (!expected.getMessage().contains(message) || expected.getMessage().contains("secret")) {
                throw new AssertionError("Unexpected error message", expected);
            }
            return;
        }
        throw new AssertionError("Expected IOException");
    }

    private static void equal(Object expected, Object actual) {
        if (!expected.equals(actual)) {
            throw new AssertionError("Expected " + expected + ", got " + actual);
        }
    }

    private interface Operation {
        void run() throws IOException;
    }

    private static final class Session implements Closeable {
        final ByteArrayInputStream responses;
        final ByteArrayOutputStream commands = new ByteArrayOutputStream();
        boolean closed;

        Session(String... lines) {
            responses = new ByteArrayInputStream((String.join("\r\n", lines) + "\r\n")
                    .getBytes(StandardCharsets.ISO_8859_1));
        }

        Nntp connect(String user, String password) throws IOException {
            return new Nntp(this, responses, commands, user, password);
        }

        String requests() {
            return new String(commands.toByteArray(), StandardCharsets.UTF_8);
        }

        @Override
        public void close() {
            closed = true;
        }
    }
}
