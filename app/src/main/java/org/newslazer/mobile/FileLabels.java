package org.newslazer.mobile;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class FileLabels {
    private static final Pattern SUFFIX = Pattern.compile(
            "(?:\\.part(\\d+)\\.(rar|7z)|\\.vol(\\d+\\+\\d+)\\.par2|\\.([a-z0-9]{1,5}))$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern HEX_OR_UUID = Pattern.compile(
            "(?:[0-9a-f]{24,}|[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12})",
            Pattern.CASE_INSENSITIVE);
    // Separate runs of digits help preserve long titles with a trailing year.
    private static final Pattern MIXED_TOKEN = Pattern.compile(
            "(?=[a-z0-9]{24,}$)[a-z0-9]*\\d+[a-z]+\\d+[a-z0-9]*",
            Pattern.CASE_INSENSITIVE);

    private static final Pattern FILE_EXTENSION = Pattern.compile(
            "(?:\\.tar\\.(?:gz|bz2|xz|zst)|\\.(?:7z|zip|rar)\\.\\d{3}|"
                    + SUFFIX.pattern() + ")$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern FOLDER_SPACING = Pattern.compile(
            "[\\p{javaWhitespace}\\p{Z}\\p{Cc}\\p{Cf}\\p{Cs}<>:\"/\\\\|?*]+");
    private static final Pattern FOLDER_EDGES = Pattern.compile("^[. ]+|[. ]+$");
    private static final Pattern RESERVED_FOLDER = Pattern.compile(
            "(?:CON|PRN|AUX|NUL|CLOCK\\$|CONIN\\$|CONOUT\\$|COM[1-9¹²³]|LPT[1-9¹²³])"
                    + "(?: *\\..*)?",
            Pattern.CASE_INSENSITIVE);
    private static final int MAX_FOLDER_BYTES = 144;

    private FileLabels() {}

    static String folder(String title, String firstFile) {
        String name = cleanFolder(title);
        if (!name.isEmpty() && !isObfuscated(name)) return name;

        String filename = firstFile == null ? "" : firstFile.trim();
        name = cleanFolder(FILE_EXTENSION.matcher(filename).replaceFirst(""));
        return name.isEmpty() || isObfuscated(name) ? "Download" : name;
    }

    private static String cleanFolder(String value) {
        if (value == null) return "";
        String name = trimFolderEdges(FOLDER_SPACING.matcher(value).replaceAll(" "));
        if (RESERVED_FOLDER.matcher(name).matches()) name = "_" + name;
        // Leave room for a collision suffix and keep each UTF-8 code point intact.
        int bytes = 0;
        int end = 0;
        while (end < name.length()) {
            int cp = name.codePointAt(end);
            bytes += cp <= 0x7f ? 1 : cp <= 0x7ff ? 2 : cp <= 0xffff ? 3 : 4;
            if (bytes > MAX_FOLDER_BYTES) break;
            end += Character.charCount(cp);
        }
        return trimFolderEdges(name.substring(0, end));
    }

    private static String trimFolderEdges(String name) {
        return FOLDER_EDGES.matcher(name).replaceAll("");
    }

    private static boolean isObfuscated(String stem) {
        return HEX_OR_UUID.matcher(stem).matches() || MIXED_TOKEN.matcher(stem).matches();
    }

    static String display(String raw, String release, int oneBasedIndex) {
        String name = raw == null ? "" : raw.trim();
        Matcher suffix = SUFFIX.matcher(name);
        boolean hasSuffix = suffix.find();
        String stem = hasSuffix ? name.substring(0, suffix.start()) : name;
        if (!name.isEmpty() && !isObfuscated(stem)) {
            return raw;
        }

        String label = "File " + oneBasedIndex;
        if (hasSuffix) {
            label += " (" + describeSuffix(suffix) + ")";
        }
        String title = release == null ? "" : release.trim();
        return title.isEmpty() ? label : title + " - " + label;
    }

    private static String describeSuffix(Matcher suffix) {
        if (suffix.group(1) != null) {
            return suffix.group(2).toUpperCase(Locale.ROOT) + " part " + suffix.group(1);
        }
        if (suffix.group(3) != null) {
            return "PAR2 volume " + suffix.group(3);
        }
        return suffix.group(4).toUpperCase(Locale.ROOT);
    }
}
