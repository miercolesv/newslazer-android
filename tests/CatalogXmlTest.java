package org.newslazer.mobile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

public final class CatalogXmlTest {
    public static void main(String[] args) throws Exception {
        parseReleaseWithOrderedSegments();
        parseMetadataOnly();
        parseScopedGroupId();
        rejectMissingSegmentsAndDtd();
        System.out.println("Catalog XML tests passed.");
    }

    private static void parseReleaseWithOrderedSegments() throws IOException {
        String xml = "<response><groups><group group-id='73' size='30' timestamp='2025-01-01' files='1'>"
                + "<title>Example &amp; Sample</title><highlighted-title><em>Example</em></highlighted-title>"
                + "<files><file articles='2'><name>sample.zip</name><articles>"
                + article(2, "second@example.org") + article(1, "&lt;first@example.org&gt;")
                + "</articles></file></files></group></groups></response>";
        List<CatalogXml.Result> results = parse(xml);
        require(results.size() == 1, "One release");
        CatalogXml.Result release = results.get(0);
        require("73".equals(release.id) && "Example & Sample".equals(release.title), "Release metadata");
        require(release.bytes == 30 && "2025-01-01".equals(release.date), "Release size and timestamp");
        require(release.entries.size() == 1, "One downloadable file");
        Nzb.Entry entry = release.entries.get(0);
        require("sample.zip".equals(entry.name), "Preserve file name");
        require(entry.segments.equals(Arrays.asList("first@example.org", "second@example.org")),
                "Sort by article number and normalize message IDs");
    }

    private static void parseMetadataOnly() throws IOException {
        String inner = "<group group-id='10' size='1000' files='2'><title>Fixture</title>"
                + "<files><file articles='1'><name>partial.zip</name><articles>" + article(1, "part@example.org")
                + "</articles></file><file articles='4'><name>metadata-only.zip</name></file></files></group>";
        CatalogXml.Result result = parse(inner).get(0);
        require("10".equals(result.id) && result.entries.isEmpty(), "Use detail request if any files lack segments");
        require(parse("<groups/>").isEmpty(), "Allow zero results");
        require(parse("<response>" + inner + "</response>").size() == 1, "Read an enveloped single release");
    }

    private static void rejectMissingSegmentsAndDtd() {
        String start = "<group group-id='10'><files><file articles='2'><name>fixture.zip</name><articles>";
        String end = "</articles></file></files></group>";
        reject(start + article(2, "second@example.org") + end);
        reject(start + article(1, "first@example.org") + article(1, "duplicate@example.org") + end);
        reject(start + article(1, "first@example.org") + article(2, "invalid identifier") + end);
        reject(start + "<article bytes='5' number='1'/>" + article(2, "second@example.org") + end);
        reject("<!DOCTYPE groups [<!ENTITY xxe SYSTEM 'file:///example'>]>"
                + "<groups><group group-id='10'><title>&xxe;</title></group></groups>");
        reject("<!DOCTYPE groups [<!ENTITY example 'inline'>]><groups/>");
        reject("<html><p>Unexpected response</p></html>");
    }

    private static void parseScopedGroupId() throws IOException {
        String xml = "<groups><group group-id='73'><id index='2' scope='4' item='131' num='0'/>"
                + "<title>Fixture</title></group></groups>";
        CatalogXml.Result release = parse(xml).get(0);
        require("131".equals(release.id) && "2".equals(release.index)
                && "4".equals(release.scope) && "0".equals(release.num), "Scoped group ID takes priority");
        require(parse("<response><group><id item='7'/></group></response>").get(0).id.equals("7"),
                "A scoped ID can identify an enveloped detail result");
    }

    private static String article(int number, String id) {
        return "<article bytes='15' number='" + number + "'><message-id>" + id + "</message-id></article>";
    }

    private static List<CatalogXml.Result> parse(String xml) throws IOException {
        return CatalogXml.parse(xml.getBytes(StandardCharsets.UTF_8));
    }

    private static void reject(String xml) {
        try {
            parse(xml);
            throw new AssertionError("Invalid catalog response accepted");
        } catch (IOException expected) {
            require(expected.getMessage().equals("The catalog did not return valid release data."),
                    "Use a bounded error message");
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
