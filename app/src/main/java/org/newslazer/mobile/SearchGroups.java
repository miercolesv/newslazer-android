package org.newslazer.mobile;

import java.io.IOException;
import java.util.*;

final class SearchGroups {
    private static final String[] STARTERS = {
        "alt.binaries.misc", "alt.binaries.e-book", "alt.binaries.sounds.lossless",
        "alt.binaries.multimedia", "alt.binaries.bloaf"
    };

    static List<String> defaults(Collection<String> saved) {
        Set<String> names = new LinkedHashSet<>();
        for (String bookmark : saved) {
            String name = bookmark.toLowerCase(Locale.ROOT);
            if (name.contains(".binaries.")) names.add(name);
            if (names.size() == HeaderSearch.MAX_GROUPS) break;
        }
        for (String starter : STARTERS) {
            if (names.size() == HeaderSearch.MAX_GROUPS) break;
            names.add(starter);
        }
        return new ArrayList<>(names);
    }

    static List<String> parse(String value) throws IOException {
        Set<String> names = new LinkedHashSet<>();
        for (String token : value.split(",", -1)) {
            String name = token.trim().toLowerCase(Locale.ROOT).replaceAll("[ \\t]*\\.[ \\t]*", ".");
            if (name.length() > 200 || !name.matches("[a-z0-9_+!-]+(?:\\.[a-z0-9_+!-]+)*"))
                throw new IOException("Enter valid group names separated by commas.");
            names.add(name);
            if (names.size() > HeaderSearch.MAX_GROUPS) throw new IOException("Choose up to eight groups.");
        }
        return new ArrayList<>(names);
    }
}
