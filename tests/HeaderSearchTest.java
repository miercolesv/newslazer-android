package org.newslazer.mobile;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public final class HeaderSearchTest {
    private static final String DATE = "Sat, 12 Dec 2026 10:00:00 +0000";
    private static final String SOON = "Sat, 12 Dec 2026 10:05:00 +0000";
    private static final String LATER = "Sat, 12 Dec 2026 11:00:00 +0000";

    public static void main(String[] args) throws IOException {
        completePostingsAreOrdered();
        incompleteAndAmbiguousPostingsAreExcluded();
        crosspostsAreDeduplicatedAndGroupsIsolated();
        indexReusesHeadersAndSkipsMissingGroup();
        indexReportsUnavailableGroupsAndOtherErrors();
        absentBinaryArticleAllowsNextRequest();
        interruptedCommandIsNotSent();
        System.out.println("HeaderSearchTest passed");
    }

    private static void completePostingsAreOrdered() throws IOException {
        Session session = new Session(
                "211 2200 1 2200 alt.binaries.test", "224 Overview",
                row(2198, "Sample \"release.zip\" yEnc (02/02) 15000", "Alice", SOON, "two"),
                row(2199, "Sample \"release.zip\" yEnc (01/02) 20000", "Alice", DATE, "one"),
                row(2200, "Sample \"release-info.txt\" yEnc", "Alice", DATE, "info"),
                ".");
        try (Nntp client = session.connect()) {
            List<Nzb.Entry> found = HeaderSearch.search(client,
                    Collections.singletonList("alt.binaries.test"), "sAmPle release");
            equal(2, found.size());
            equal("release-info.txt", found.get(0).name);
            equal("release.zip", found.get(1).name);
            equal(Arrays.asList("one@example.org", "two@example.org"), found.get(1).segments);
        }
        equal("GROUP alt.binaries.test\r\nOVER 201-2200\r\n", session.requests());
    }

    private static void incompleteAndAmbiguousPostingsAreExcluded() throws IOException {
        Session session = new Session("211 120 1 120 alt.binaries.test", "224 Overview",
                row(100, "One \"target.zip\" yEnc (1/2)", "Alice", DATE, "one"),
                row(101, "One \"target.zip\" yEnc (1/2)", "Alice", SOON, "fake"),
                row(102, "One \"target.zip\" yEnc (2/2)", "Alice", SOON, "two"),
                row(103, "Two target.zip (1/2) yEnc", "Alice", DATE, "first"),
                row(104, "Two target.zip (2/2) yEnc", "Bob", DATE, "other"),
                row(105, "Three target.zip yEnc (1/2)", "Alice", DATE, "early"),
                row(106, "Three target.zip yEnc (2/2)", "Alice", LATER, "late"),
                row(107, "Four target.zip yEnc (1/2)", "Alice", DATE, "shared"),
                row(108, "Four target.zip yEnc (2/2)", "Alice", DATE, "shared"),
                row(109, "Five target.zip yEnc", "Alice", DATE, "reply")
                        + "\t<parent@example.org>\t20\t1",
                row(110, "Six target.zip yEnc (1/2)", "Alice", DATE, "partial"),
                row(111, "Seven target.zip yEnc (2/1)", "Alice", DATE, "invalid"),
                row(112, "Valid target.txt yEnc", "Alice", DATE, "valid"),
                ".");
        try (Nntp client = session.connect()) {
            List<Nzb.Entry> found = HeaderSearch.search(client,
                    Collections.singletonList("alt.binaries.test"), "target");
            equal(1, found.size());
            equal("target.txt", found.get(0).name);
        }
    }

    private static void crosspostsAreDeduplicatedAndGroupsIsolated() throws IOException {
        Session session = new Session(
                "211 3 1 3 alt.binaries.one", "224 Overview",
                row(1, "\"split.zip\" (1/2) yEnc", "Alice", DATE, "first"),
                row(2, "\"sample.zip\" yEnc (1/1)", "Alice", DATE, "sample"),
                ".",
                "211 3 1 3 alt.binaries.two", "224 Overview",
                row(1, "\"split.zip\" (2/2) yEnc", "Alice", DATE, "second"),
                row(2, "\"sample.zip\" yEnc (1/1)", "Alice", DATE, "sample"),
                ".");
        try (Nntp client = session.connect()) {
            List<Nzb.Entry> found = HeaderSearch.search(client,
                    Arrays.asList("alt.binaries.one", "alt.binaries.two", "alt.binaries.one"),
                    "zip");
            equal(1, found.size());
            equal("sample.zip", found.get(0).name);
        }
    }

    private static void indexReusesHeadersAndSkipsMissingGroup() throws IOException {
        List<String> groups = Arrays.asList("alt.binaries.absent", "alt.binaries.one", "alt.binaries.two");
        Session session = new Session("411 No such newsgroup",
                "211 2 1 2 alt.binaries.one", "224 Overview",
                row(1, "First alias \"release.zip\" yEnc", "Alice", DATE, "shared"),
                row(2, "Readme \"release.txt\" yEnc", "Alice", DATE, "readme"), ".",
                "211 1 1 1 alt.binaries.two", "224 Overview",
                row(1, "Second alias \"release.zip\" yEnc", "Alice", DATE, "shared"), ".");
        ArrayList<String> progress = new ArrayList<>();
        HeaderSearch.Index index;
        try (Nntp client = session.connect()) {
            index = HeaderSearch.build(client, groups, progress::add);
        }
        equal(groups, progress);
        equal(2, index.groupCount());
        equal("release.zip", index.search("second alias").get(0).name);
        equal("release.txt", index.search("readme").get(0).name);
        equal(1, index.search("alias").size());
        equal(2, index.search("release").size());
        equal(0, index.search("unknown").size());
        equal("GROUP alt.binaries.absent\r\nGROUP alt.binaries.one\r\nOVER 1-2\r\n"
                + "GROUP alt.binaries.two\r\nOVER 1-1\r\n", session.requests());
    }

    private static void indexReportsUnavailableGroupsAndOtherErrors() throws IOException {
        List<String> groups = Arrays.asList("alt.binaries.one", "alt.binaries.two");
        try (Nntp client = new Session("411 No such newsgroup", "411 No such newsgroup").connect()) {
            HeaderSearch.build(client, groups, group -> {});
            throw new AssertionError("Expected unavailable groups error");
        } catch (IOException expected) {
            equal("None of the selected newsgroups are available on this server.", expected.getMessage());
        }
        Session denied = new Session("480 Authentication required");
        try (Nntp client = denied.connect()) {
            HeaderSearch.build(client, groups, group -> {});
            throw new AssertionError("Expected authentication error");
        } catch (IOException expected) {
            equal("Open newsgroup failed (NNTP 480).", expected.getMessage());
        }
        equal("GROUP alt.binaries.one\r\n", denied.requests());
    }

    private static void absentBinaryArticleAllowsNextRequest() throws IOException {
        Session session = new Session("430 No such article", "222 Body follows", "present", ".");
        try (Nntp client = session.connect()) {
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            try {
                client.binary("absent@example.org", data);
                throw new AssertionError("Expected ArticleUnavailableException");
            } catch (Nntp.ArticleUnavailableException expected) {
                equal(0, data.size());
            }
            client.binary("present@example.org", data);
            equal("present\r\n", data.toString("US-ASCII"));
        }
    }

    private static void interruptedCommandIsNotSent() throws IOException {
        Session session = new Session();
        try (Nntp client = session.connect()) {
            Thread.currentThread().interrupt();
            try {
                client.binary("present@example.org", new ByteArrayOutputStream());
                throw new AssertionError("Expected InterruptedIOException");
            } catch (InterruptedIOException expected) {
                equal("", session.requests());
            } finally {
                Thread.interrupted();
            }
        }
    }

    private static String row(int number, String subject, String from, String date, String localId) {
        return number + "\t" + subject + "\t" + from + "\t" + date + "\t<"
                + localId + "@example.org>";
    }

    private static void equal(Object expected, Object actual) {
        if (!expected.equals(actual)) {
            throw new AssertionError("Expected " + expected + ", got " + actual);
        }
    }

    private static final class Session {
        private final ByteArrayOutputStream output = new ByteArrayOutputStream();
        private final byte[] response;

        Session(String... lines) {
            response = ("200 Ready\r\n" + String.join("\r\n", lines) + "\r\n")
                    .getBytes(StandardCharsets.UTF_8);
        }

        Nntp connect() throws IOException {
            return new Nntp(output, new ByteArrayInputStream(response), output, "", "");
        }

        String requests()  {
            return new String(output.toByteArray(), StandardCharsets.US_ASCII);
        }
    }
}
