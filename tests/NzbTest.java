import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import org.newslazer.mobile.Nzb;

public final class NzbTest {
    private static final String XML_HEADER = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>";
    private static final String ROOT = "<nzb xmlns=\"http://www.newzbin.com/DTD/2003/nzb\">";

    public static void main(String[] args) throws IOException {
        parsesStandardNzb();
        parsesUtf16();
        leavesStreamOpen();
        rejectsMalformedSegments();
        rejectsInternalDtd();
        System.out.println("NZB tests passed");
    }

    private static void parsesStandardNzb() throws IOException {
        String header = XML_HEADER
                + "<!-- harmless <!DOCTYPE sample [ ]> -->"
                + "<!DOCTYPE nzb PUBLIC \"-//newzBin//DTD NZB 1.1//EN\" "
                + "\"http://nzb.test/nzb-1.1.dtd\">";
        String first = "<file subject=\"[1/2] &quot;../archive.part01.rar&quot; yEnc (1/2)\">"
                + "<groups><group>alt.example</group></groups><segments>"
                + segment(2, 100, "&lt;second@example.test&gt;")
                + segment(1, 200, " first@example.test ")
                + "</segments></file>";
        String second = file(segment(1, 300, "unquoted@example.test"));
        List<Nzb.Entry> entries = parse(header + ROOT + "<head><meta type=\"title\">Test</meta></head>"
                + first + second + "</nzb>");
        check(entries.size() == 2, "Two files were expected");
        check(entries.get(0).name.equals("archive.part01.rar"), "Filename must exclude its path");
        check(entries.get(0).bytes == 300, "Segment sizes must add up");
        check(entries.get(0).segments.equals(Arrays.asList("first@example.test", "second@example.test")),
                "Message IDs must be sorted by segment number and normalized");
        check(entries.get(1).name.equals("sample.bin"), "An unquoted name must work");
    }

    private static void parsesUtf16() throws IOException {
        String input = "<?xml version=\"1.0\" encoding=\"UTF-16\"?>"
                + ROOT + file(segment(1, 10, "utf16@example.test")) + "</nzb>";
        List<Nzb.Entry> entries = Nzb.parse(new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_16)));
        check(entries.get(0).segments.get(0).equals("utf16@example.test"), "UTF-16 must be accepted");
    }

    private static void leavesStreamOpen() throws IOException {
        String input = ROOT + file(segment(1, 10, "sample@example.test")) + "</nzb>";
        ByteArrayInputStream stream = new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)) {
            @Override public void close() {
                throw new AssertionError("The parser closed the caller's stream");
            }
        };
        Nzb.parse(stream);
    }

    private static void rejectsMalformedSegments() throws IOException {
        reject(ROOT + file(segment(2, 10, "gap@example.test")) + "</nzb>", "missing segment");
        reject(ROOT + file(segment(1, 10, "first@example.test")
                + segment(1, 10, "duplicate@example.test")) + "</nzb>", "duplicate segment");
        reject(ROOT + file(segment(1, -1, "negative@example.test")) + "</nzb>", "size or number");
        reject(ROOT + file(segment(1, 10, "encoded&#13;newline@example.test")) + "</nzb>", "message ID");
        reject(ROOT + file(segment(1, 10, "<child/>")) + "</nzb>", "markup inside");
    }

    private static void rejectsInternalDtd() throws IOException {
        String externalEntity = "<!DOCTYPE nzb [<!ENTITY test SYSTEM \"file:///unused\">]>";
        String entityNzb = externalEntity + ROOT + file(segment(1, 10, "&test;")) + "</nzb>";
        reject(entityNzb, "Internal DTDs");
        String disguised = "<!DOCTYPE nzb PUBLIC '-//example//' 'http://nzb.test/quoted[>' "
                + "[<!ENTITY part 'example'>]>" + ROOT + file(segment(1, 10, "&part;")) + "</nzb>";
        reject(disguised, "Internal DTDs");
    }

    private static String file(String segments) {
        return "<file subject=\"sample.bin yEnc (1/2)\"><segments>"
                + segments + "</segments></file>";
    }

    private static String segment(int number, long bytes, String id) {
        return "<segment bytes=\"" + bytes + "\" number=\"" + number + "\">" + id + "</segment>";
    }

    private static List<Nzb.Entry> parse(String xml) throws IOException {
        return Nzb.parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
    }

    private static void reject(String xml, String reason) throws IOException {
        try {
            parse(xml);
        } catch (IOException expected) {
            check(expected.getMessage().contains(reason), "Unexpected error " + expected);
            return;
        }
        throw new AssertionError("Expected parsing failure: " + reason);
    }

    private static void check(boolean passed, String message) {
        if (!passed) throw new AssertionError(message);
    }
}
