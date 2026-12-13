package org.newslazer.mobile;

public final class FileLabelsTest {
    private static final String HASH = "4f3d9d148f5932ebbcda42e153deec12";
    private static final String TOKEN = "mN9gHt7pX0rLcV28wZ3sAfqJ";

    public static void main(String[] args) {
        check("My Release - File 1 (RAR part 01)",
                FileLabels.display(HASH + ".part01.rar", "My Release", 1));
        check("My Release - File 2 (PAR2 volume 00+01)",
                FileLabels.display(TOKEN + ".vol00+01.PAR2", "My Release", 2));
        check("My Release - File 3 (PAR2)", FileLabels.display(HASH + ".par2", "My Release", 3));
        check("My Release - File 4", FileLabels.display(TOKEN, "My Release", 4));
        check("File 5 (MKV)", FileLabels.display(HASH + ".mkv", " ", 5));
        check("File 6", FileLabels.display(null, null, 6));
        check("File 7 (ZIP)", FileLabels.display("a2b3c4d5-11aa-22bb-33cc-a2b3c4d5e6f7.zip", "", 7));
        check("The.Show.S01E01.1080p.part01.rar",
                FileLabels.display("The.Show.S01E01.1080p.part01.rar", "My Release", 1));
        check("LongCompilationOfChristmasSongs2024.mkv",
                FileLabels.display("LongCompilationOfChristmasSongs2024.mkv", "My Release", 1));
        check("The.Show.S01E01", FileLabels.folder("The.Show.S01E01", "ignored.rar"));
        check("Episode.mkv", FileLabels.folder("Episode.mkv", "ignored.rar"));
        check("The.Show.S01E01", FileLabels.folder("", "The.Show.S01E01.part01.rar"));
        check("Debian.13", FileLabels.folder(null, "Debian.13.7z.001"));
        check("Debian.13", FileLabels.folder(null, "Debian.13.tar.gz"));
        check("Download", FileLabels.folder("", HASH + ".vol00+01.par2"));
        check("Download", FileLabels.folder("..\\..", null));
        check("_Con.txt", FileLabels.folder("Con.txt", null));
        check("Two discs", FileLabels.folder(" .Two:/\\" + (char) 0 + " discs?.. ", null));
        StringBuilder longTitle = new StringBuilder();
        for (int i = 0; i < 80; i++) longTitle.append("🌍");
        String shortened = FileLabels.folder(longTitle.toString(), "");
        check(longTitle.substring(0, 72), shortened);
        check(shortened, FileLabels.folder(shortened, ""));
        System.out.println("File label tests passed");
    }

    private static void check(String expected, String actual) {
        if (!expected.equals(actual)) {
            throw new AssertionError("Expected \"" + expected + "\", got \"" + actual + "\"");
        }
    }
}
