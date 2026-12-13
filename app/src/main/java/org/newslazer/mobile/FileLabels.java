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

    private FileLabels() {}

    static String display(String raw, String release, int oneBasedIndex) {
        String name = raw == null ? "" : raw.trim();
        Matcher suffix = SUFFIX.matcher(name);
        boolean hasSuffix = suffix.find();
        String stem = hasSuffix ? name.substring(0, suffix.start()) : name;
        if (!name.isEmpty() && !HEX_OR_UUID.matcher(stem).matches()
                && !MIXED_TOKEN.matcher(stem).matches()) {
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
