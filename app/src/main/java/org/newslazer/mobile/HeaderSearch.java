package org.newslazer.mobile;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Searches a bounded window of NNTP overview headers for complete yEnc postings. */
public final class HeaderSearch {
    public static final int MAX_GROUPS = 8;
    public static final int OVERVIEW_LIMIT = 2000;
    private static final int MAX_RESULTS = 100;
    private static final long MAX_POSTING_SPAN_SECONDS = 30 * 60;
    private static final String PART = "\\(\\s*(\\d{1,4})\\s*/\\s*(\\d{1,4})\\s*\\)";
    private static final String TRAILING_BYTES = "(?:\\s+\\d{1,15}(?:\\s+bytes)?)?";
    private static final Pattern MULTIPART = Pattern.compile(
            "^(.+?)\\s+yenc\\s*" + PART + TRAILING_BYTES + "\\s*$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern PART_BEFORE_MARKER = Pattern.compile(
            "^(.+?)\\s+" + PART + "\\s+yenc" + TRAILING_BYTES + "\\s*$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern SINGLE = Pattern.compile(
            "^(.+?)\\s+yenc" + TRAILING_BYTES + "\\s*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern QUOTED_NAME = Pattern.compile("\"([^\"\\p{Cntrl}]{1,255})\"\\s*$");
    private static final Pattern UNQUOTED_NAME = Pattern.compile(
            "(?:^|\\s)([^\\s\"\\\\/]{1,240}\\.[A-Za-z0-9]{1,12})\\s*$");
    private static final Pattern MESSAGE_ID = Pattern.compile("<[!-;=?-~]{1,248}>");

    private HeaderSearch() {}

    public static List<Nzb.Entry> search(Nntp client, List<String> groups, String query)
            throws IOException {
        String[] words = searchWords(query);
        return build(client, groups, group -> {}).search(words);
    }

    public static Index build(Nntp client, List<String> groups, Consumer<String> progress)
            throws IOException {
        Set<String> selected = new LinkedHashSet<>(groups);
        if (selected.isEmpty() || selected.size() > MAX_GROUPS) {
            throw new IOException("Choose up to eight newsgroups to search.");
        }
        List<Index> parts = new ArrayList<>();
        for (String group : selected) {
            checkCancelled();
            progress.accept(group);
            Index part = buildGroup(client, group);
            if (part != null) parts.add(part);
        }
        return combine(parts);
    }

    static Index buildGroup(Nntp client, String group) throws IOException {
        List<Nntp.Article> articles;
        try {
            articles = client.articles(group, OVERVIEW_LIMIT);
        } catch (Nntp.GroupUnavailableException missing) {
            return null;
        }
        List<IndexedPosting> indexed = new ArrayList<>();
        Map<List<String>, Posting> postings = new LinkedHashMap<>();
        for (Nntp.Article article : articles) {
            checkCancelled();
            if (!article.references.isEmpty() || article.subject.length() > 2048
                    || article.from.isEmpty() || article.from.length() > 1024
                    || article.date.length() > 128) {
                continue;
            }
            Subject subject = Subject.parse(article.subject);
            if (subject == null) continue;
            // Exact subject prefix and sender are scoped to one newsgroup.
            // Without this isolation, similarly named files can be mixed.
            List<String> identity = java.util.Arrays.asList(
                    subject.prefix, article.from, subject.layout, String.valueOf(subject.total));
            Posting posting = postings.get(identity);
            if (posting == null) {
                posting = new Posting(subject.prefix, subject.name, subject.total, article.date);
                postings.put(identity, posting);
            }
            posting.add(subject.part, article);
        }
        for (Posting posting : postings.values()) {
            checkCancelled();
            List<String> ids = posting.completeIds();
            if (ids != null) {
                Nzb.Entry entry = Nzb.fromHeaders(posting.name, ids);
                indexed.add(new IndexedPosting(posting.prefix.toLowerCase(Locale.ROOT), entry));
            }
        }
        return new Index(1, indexed);
    }

    static Index combine(List<Index> parts) throws IOException {
        if (parts.isEmpty()) {
            throw new IOException("None of the selected newsgroups are available on this server.");
        }
        List<IndexedPosting> indexed = new ArrayList<>();
        for (Index part : parts) indexed.addAll(part.postings);
        return new Index(parts.size(), indexed);
    }

    private static String[] searchWords(String query) throws IOException {
        if (query == null || query.trim().isEmpty() || query.length() > 200) {
            throw new IOException("Enter a file search of 1–200 characters.");
        }
        return query.trim().toLowerCase(Locale.ROOT).split("\\s+");
    }

    private static boolean matches(String text, String[] words) {
        for (String word : words) {
            if (!text.contains(word)) return false;
        }
        return true;
    }

    public static final class Index {
        private final int groupCount;
        private final List<IndexedPosting> postings;

        private Index(int groupCount, List<IndexedPosting> postings) {
            this.groupCount = groupCount;
            this.postings = Collections.unmodifiableList(postings);
        }

        public int groupCount() {
            return groupCount;
        }

        public List<Nzb.Entry> search(String query) throws IOException {
            return search(searchWords(query));
        }

        private List<Nzb.Entry> search(String[] words) throws IOException {
            List<Nzb.Entry> results = new ArrayList<>();
            Set<List<String>> emitted = new HashSet<>();
            for (IndexedPosting posting : postings) {
                checkCancelled();
                if (matches(posting.text, words) && emitted.add(posting.entry.segments)) {
                    results.add(posting.entry);
                    if (results.size() == MAX_RESULTS) break;
                }
            }
            return Collections.unmodifiableList(results);
        }
    }

    private static final class IndexedPosting {
        final String text;
        final Nzb.Entry entry;

        IndexedPosting(String text, Nzb.Entry entry) {
            this.text = text;
            this.entry = entry;
        }
    }

    private static void checkCancelled() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("File search cancelled.");
        }
    }

    private static Long postingTime(String date) {
        // Some servers append a parenthesized zone name to the numeric offset.
        int comment = date.indexOf(" (");
        String value = comment < 0 ? date : date.substring(0, comment);
        try {
            return ZonedDateTime.parse(value.trim(), DateTimeFormatter.RFC_1123_DATE_TIME)
                    .toEpochSecond();
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }

    private static final class Subject {
        final String prefix;
        final String name;
        final String layout;
        final int part;
        final int total;

        private Subject(String prefix, String name, String layout, int part, int total) {
            this.prefix = prefix;
            this.name = name;
            this.layout = layout;
            this.part = part;
            this.total = total;
        }

        static Subject parse(String text) {
            Matcher multipart = MULTIPART.matcher(text);
            if (multipart.matches()) return create(multipart, "suffix", true);
            Matcher reversed = PART_BEFORE_MARKER.matcher(text);
            if (reversed.matches()) return create(reversed, "prefix", true);
            Matcher single = SINGLE.matcher(text);
            return single.matches() ? create(single, "single", false) : null;
        }

        private static Subject create(Matcher match, String layout, boolean numbered) {
            String prefix = match.group(1).trim();
            int part = numbered ? Integer.parseInt(match.group(2)) : 1;
            int total = numbered ? Integer.parseInt(match.group(3)) : 1;
            if (part < 1 || part > total || total > OVERVIEW_LIMIT) return null;
            Matcher quoted = QUOTED_NAME.matcher(prefix);
            if (quoted.find() && !quoted.group(1).trim().isEmpty()) {
                return new Subject(prefix, quoted.group(1), layout, part, total);
            }
            Matcher unquoted = UNQUOTED_NAME.matcher(prefix);
            if (unquoted.find()) {
                return new Subject(prefix, unquoted.group(1), layout, part, total);
            }
            return null;
        }
    }

    private static final class Posting {
        final String prefix;
        final String name;
        final int total;
        final String firstDate;
        final Map<Integer, String> parts = new TreeMap<>();
        final Set<String> ids = new HashSet<>();
        Long earliest;
        Long latest;
        boolean ambiguous;

        Posting(String prefix, String name, int total, String firstDate) {
            this.prefix = prefix;
            this.name = name;
            this.total = total;
            this.firstDate = firstDate;
            earliest = latest = postingTime(firstDate);
        }

        void add(int part, Nntp.Article article) {
            if (ambiguous) return;
            String id = article.messageId;
            if (!MESSAGE_ID.matcher(id).matches() || article.date.isEmpty()
                    || parts.containsKey(part) || !ids.add(id)) {
                ambiguous = true;
                return;
            }
            if (!firstDate.equals(article.date)) {
                Long time = postingTime(article.date);
                if (earliest == null || time == null) {
                    ambiguous = true;
                    return;
                }
                earliest = Math.min(earliest, time);
                latest = Math.max(latest, time);
                if (latest - earliest > MAX_POSTING_SPAN_SECONDS) {
                    ambiguous = true;
                    return;
                }
            }
            parts.put(part, id);
        }

        List<String> completeIds() {
            return !ambiguous && parts.size() == total ? new ArrayList<>(parts.values()) : null;
        }
    }
}
