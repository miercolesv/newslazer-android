package org.newslazer.mobile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;

public final class CatalogTest {
    private static final String SCOPED_ID = "<id index='2' scope='4' item='131' num='0'/>";
    private static final String LOGIN = "<response><body><login/></body></response>";
    private static final String FILES = "<files><file articles='1'><name>fixture.zip</name><articles>"
            + "<article bytes='15' number='1'><message-id>part@example.org</message-id></article>"
            + "</articles></file></files>";

    public static void main(String[] args) throws IOException {
        searchAndOpenReleases();
        rejectLoginFailureBeforeSearching();
        restrictProviderAccounts();
        System.out.println("Catalog tests passed.");
    }

    private static void searchAndOpenReleases() throws IOException {
        Server server = new Server();
        server.add(LOGIN, "<groups><group group-id='73'><title>Plain</title></group>"
                + "<group>" + SCOPED_ID + "<title>Scoped</title></group></groups>");
        server.add(LOGIN, "<group group-id='73'>" + FILES + "</group>");
        server.add(LOGIN, "<group>" + SCOPED_ID + FILES + "</group>");
        Catalog client = new Catalog("test&user", "test\"pass", server);
        List<CatalogXml.Result> results = client.search("A&B <Example>", 2);
        require(results.size() == 2, "Read both release types");
        for (CatalogXml.Result release : results) {
            List<Nzb.Entry> entries = client.open(release);
            require(entries.size() == 1 && entries.get(0).segments.get(0).equals("part@example.org"),
                    "Prepare the release for downloading");
        }
        require(client.search("A&B <Example>", 2) == results, "Reuse recent page");
        require(client.open(results.get(0)).size() == 1, "Reuse recent details");
        require(server.requests.size() == 6 && server.opens == 3 && server.closes == 3,
                "Each authenticated connection must close");
        String login = server.requests.get(0);
        require(login.contains("<key>NL</key>"), "Select the Eweka catalog tenant");
        require(login.contains("username=\"test&amp;user\"") && login.contains("password=\"test&quot;pass\""),
                "Escape login attributes");
        String search = server.requests.get(1);
        require(search.contains("<groups hits=\"true\" page=\"2\" per-page=\"100\">")
                && search.contains("<searchterm>A&amp;B &lt;Example&gt;</searchterm>"),
                "Escape global query and keep its page");
        require(!search.contains("newsgroups"), "Search across all indexed binary groups");
        require(search.contains("<key>NL</key>") && search.contains("username=\"test&amp;user\""),
                "Identify the Eweka account on the search request");
        require(server.requests.get(3).contains("<group complete=\"true\" group-id=\"73\"/>"), "Plain details");
        require(server.requests.get(5).contains("<group complete=\"true\"><id index=\"2\" scope=\"4\""
                + " item=\"131\" num=\"0\"/></group>"), "Scoped details");
    }

    private static void rejectLoginFailureBeforeSearching() {
        for (String rejected : new String[] {
                "<response><body><login success='false'/></body></response>",
                "<response><body><login/><error/></body></response>",
                "<groups/>"
        }) {
            Server server = new Server();
            server.add(rejected);
            try {
                new Catalog("user", "test-password", server).search("test", 0);
                throw new AssertionError("Login unexpectedly passed");
            } catch (IOException expected) {
                require(!expected.getMessage().contains("test-password"), "Failure messages omit credentials");
            }
            require(server.requests.size() == 1 && server.closes == 1, "Close connection without sending a query");
        }
    }

    private static void restrictProviderAccounts() {
        require(Catalog.supports("NEWS.EWEKA.NL"), "Recognize the provider host case-insensitively");
        for (String host : new String[] {"news.eweka.nl.example.org", "other.test"}) {
            require(!Catalog.supports(host), "Other providers lack access");
            try {
                Catalog.forAccount(host, "user", "test-password", "");
                throw new AssertionError("Unrelated credentials accepted");
            } catch (IOException expected) {
                require(!expected.getMessage().contains("test-password"), "Provider error omits credentials");
            }
        }
    }

    private static void require(boolean passed, String message) {
        if (!passed) throw new AssertionError(message);
    }

    private static final class Server implements Catalog.Connect {
        final List<String> requests = new ArrayList<>();
        final Queue<Queue<byte[]>> sessions = new ArrayDeque<>();
        int opens, closes;

        void add(String... replies) {
            Queue<byte[]> session = new ArrayDeque<>();
            for (String reply : replies) session.add(reply.getBytes(StandardCharsets.UTF_8));
            sessions.add(session);
        }

        @Override public Catalog.Transport open() {
            opens++;
            Queue<byte[]> session = sessions.remove();
            return new Catalog.Transport() {
                @Override public byte[] exchange(byte[] request) {
                    requests.add(new String(request, StandardCharsets.UTF_8));
                    return session.remove();
                }

                @Override public void close() {
                    closes++;
                    require(session.isEmpty(), "Process all scripted responses");
                }
            };
        }
    }
}
