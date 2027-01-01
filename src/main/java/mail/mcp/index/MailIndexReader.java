package mail.mcp.index;

import mail.mcp.model.DateRange;
import mail.mcp.model.MessageCard;
import mail.mcp.model.MessageCopy;
import mail.mcp.model.SearchHit;
import mail.mcp.model.SearchResults;
import mail.mcp.model.SenderSummary;
import mail.mcp.model.ThreadResults;
import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.LongPoint;
import org.apache.lucene.document.NumericDocValuesField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.ReaderUtil;
import org.apache.lucene.index.Term;
import org.apache.lucene.queryparser.simple.SimpleQueryParser;
import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.MatchAllDocsQuery;
import org.apache.lucene.search.MatchNoDocsQuery;
import org.apache.lucene.search.PrefixQuery;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.ScoreDoc;
import org.apache.lucene.search.ScoreMode;
import org.apache.lucene.search.Sort;
import org.apache.lucene.search.SortField;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.store.FSDirectory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Read-only snapshot of the last committed catalog; never takes the writer lock. */
public final class MailIndexReader implements AutoCloseable {
    private static final Pattern FULL_ADDRESS = Pattern.compile("[^\\s\"@]+@[^\\s\"@]+\\.[^\\s\"@]+");
    private static final Pattern HEADER_ID = Pattern.compile("<[^<>\\s]+>", Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern SENDER = Pattern.compile(".*<([^\\s<>@,]+@[^\\s<>@,]+)>|([^\\s<>@,]+@[^\\s<>@,]+)", Pattern.DOTALL);
    private static final Pattern SEVERAL_SENDERS = Pattern.compile(">\\s*,");
    private static final Set<String> COPY_FIELDS = Set.of("key", "ref", "messageId", "date", "from", "subject");
    private static final Set<String> THREAD_FIELDS = Set.of("key", "ref", "messageId", "date", "from", "subject", "inReplyTo", "references");
    private static final Set<String> CARD_FIELDS = Set.of("key", "ref", "date", "from", "subject", "attachmentNames", "state",
            "read", "flagged", "labels");
    private final FSDirectory directory;
    private final DirectoryReader reader;
    private final IndexSearcher searcher;
    private final WordForms forms;
    private final Analyzer analyzer;

    private MailIndexReader(FSDirectory directory, DirectoryReader reader, WordForms forms) {
        this.directory = directory;
        this.reader = reader;
        this.searcher = new IndexSearcher(reader);
        this.forms = forms;
        this.analyzer = MailAnalyzers.analyzer(forms);
    }

    /** Empty when index/ has no commit yet. Opens the last commit; one reader per tool call. */
    public static Optional<MailIndexReader> open(Path connectionDir) {
        return open(connectionDir, WordForms.none());
    }

    public static Optional<MailIndexReader> open(Path connectionDir, WordForms forms) {
        Path path = connectionDir.resolve("index");
        if (!Files.isDirectory(path)) { return Optional.empty(); }
        try {
            FSDirectory directory = FSDirectory.open(path);
            try {
                if (DirectoryReader.indexExists(directory)) {
                    return Optional.of(new MailIndexReader(directory, DirectoryReader.open(directory), forms));
                }
            } catch (IOException | RuntimeException e) {
                try { directory.close(); } catch (IOException closeError) { e.addSuppressed(closeError); }
                throw e;
            }
            directory.close();
            return Optional.empty();
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }

    public int count(String folderKey) {
        try { return searcher.count(new PrefixQuery(new Term("ref", folderKey + "/"))); }
        catch (IOException e) { throw new UncheckedIOException(e); }
    }

    public boolean current() {
        try { return MailIndex.SCHEMA.equals(reader.getIndexCommit().getUserData().get("schema")); }
        catch (IOException e) { throw new UncheckedIOException(e); }
    }

    public boolean wordFormsCurrent() {
        try { return java.util.Objects.equals(reader.getIndexCommit().getUserData().get("wordForms"), forms.hash()); }
        catch (IOException e) { throw new UncheckedIOException(e); }
    }

    public SearchResults search(String query, SearchField field, String folderKey, int offset, int limit) {
        return search(query, field, folderKey, offset, limit, null);
    }

    public SearchResults search(String query, SearchField field, String folderKey, int offset, int limit,
                                UnaryOperator<String> outputText) {
        return search(query, field, folderKey, offset, limit, outputText, DateRange.parse(null, null), null);
    }

    private record Winner(ScoreDoc hit, int priority, int position, int ordinal) {
        boolean preferredTo(Winner other) {
            if (hit.score != other.hit.score) { return hit.score > other.hit.score; }
            if (priority != other.priority) { return priority < other.priority; }
            if (position != other.position) { return position < other.position; }
            return ordinal < other.ordinal;
        }
    }

    private record Matches(List<List<String>> groups, Map<String, Document> identities,
                           Map<String, Winner> winners, Query parsed) { }

    private Matches matches(String query, SearchField field, String folderKey, DateRange range, String from)
            throws IOException {
        boolean dateOnly = query == null || query.isBlank();
        Query parsed = dateOnly ? new MatchAllDocsQuery() : parseText(query, field);
        boolean messagesOnly = dateOnly || (field != SearchField.ANY && field != SearchField.BODY
                && field != SearchField.ATTACHMENT_TEXT);
        Query filtered = filtered(parsed, folderKey, range, from, messagesOnly);
        var sort = dateOnly ? dateSort() : new Sort(SortField.FIELD_SCORE, new SortField("keySort", SortField.Type.STRING));
        var top = searcher.search(filtered, Math.max(1, searcher.count(filtered)), sort, !dateOnly);
        var winners = new LinkedHashMap<String, Winner>();
        var fields = searcher.storedFields();
        var coordinates = Set.of("owner", "source", "position", "ordinal");
        var weight = field == SearchField.ANY && !dateOnly
                ? searcher.createWeight(searcher.rewrite(parsed), ScoreMode.COMPLETE_NO_SCORES, 1) : null;
        for (var hit : top.scoreDocs) {
            var doc = fields.document(hit.doc, coordinates);
            String source = doc.get("source");
            int priority = 2;
            if (source != null) {
                priority = 0;
                if (weight != null) {
                    var leaf = reader.leaves().get(ReaderUtil.subIndex(hit.doc, reader.leaves()));
                    var match = weight.matches(leaf, hit.doc - leaf.docBase);
                    // Subject and filename alone belong to the MESSAGE, never an arbitrary chunk.
                    if (match.getMatches(source) == null && match.getMatches(source + "_en") == null) {
                        if (match.getMatches("breadcrumb") == null && match.getMatches("breadcrumb_en") == null) { continue; }
                        priority = 1;
                    }
                }
            }
            var winner = new Winner(hit, priority, doc.getField("position") == null ? -1
                    : doc.getField("position").numericValue().intValue(), source == null ? -1 : Integer.parseInt(doc.get("ordinal")));
            winners.merge(doc.get("owner"), winner, (old, next) -> next.preferredTo(old) ? next : old);
        }
        var identities = new HashMap<String, Document>();
        for (var entry : winners.entrySet()) {
            int id = entry.getValue().ordinal() < 0 ? entry.getValue().hit().doc : messageId(entry.getKey());
            identities.put(entry.getKey(), fields.document(id, COPY_FIELDS));
        }
        return new Matches(groups(List.copyOf(winners.keySet()), identities), identities, winners, dateOnly ? null : parsed);
    }

    private int messageId(String key) throws IOException {
        var hits = searcher.search(new TermQuery(new Term("key", key)), 1).scoreDocs;
        if (hits.length == 0) { throw new IllegalArgumentException("Unknown message key"); }
        return hits[0].doc;
    }

    public SearchResults search(String query, SearchField field, String folderKey, int offset, int limit,
                                UnaryOperator<String> outputText, DateRange range, String from) {
        if (offset < 0 || limit < 1) { throw new IllegalArgumentException("Invalid offset or limit"); }
        try {
            var matches = matches(query, field, folderKey, range, from);
            int total = matches.groups.size();
            if (offset >= total) { return new SearchResults(total, List.of()); }
            int end = (int) Math.min(total, (long) offset + limit);
            var snippets = matches.parsed == null ? null : new SearchSnippets(matches.parsed, outputText, analyzer);
            List<SearchHit> hits = new ArrayList<>();
            var fields = searcher.storedFields();
            for (var group : matches.groups.subList(offset, end)) {
                var key = group.getFirst();
                var winner = matches.winners.get(key);
                var doc = fields.document(messageId(key));
                var copies = copies(group, matches.identities);
                float score = snippets == null ? 0 : winner.hit.score;
                if (winner.ordinal < 0) {
                    hits.add(new SearchHit(card(doc), score, null, null, null, null, null, copies));
                } else {
                    var passage = fields.document(winner.hit.doc);
                    String source = passage.get("source");
                    String snippet = snippets.render(source, passage.get(source));
                    String file = passage.get("file");
                    String name = file == null ? null : MailIndex.catalog(doc).message().attachments().get(winner.position).name();
                    hits.add(new SearchHit(card(doc), score, snippet, winner.ordinal, passage.get("breadcrumb"),
                            file, name == null || name.isBlank() ? file : name, copies));
                }
            }
            return new SearchResults(total, List.copyOf(hits));
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }

    public record Entry(String folder, String error, MessageCard card, MailIndex.Catalog catalog) { }

    public Entry entry(String key) {
        try {
            var doc = searcher.storedFields().document(messageId(key));
            return new Entry(doc.get("folder"), doc.get("error"), card(doc), MailIndex.catalog(doc));
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }

    public record Passage(String text, String breadcrumb, int chunk, int totalChunks, Integer nextChunk) { }

    public Passage passage(String key, String file, Integer chunk, int count) {
        int n = chunk == null ? 0 : chunk;
        if (n < 0 || n >= Math.max(1, count)) { throw new IllegalArgumentException("Invalid chunk"); }
        if (count == 0) { return new Passage(null, null, 0, 0, null); }
        String source = file == null ? "body" : "attachmentText";
        var lookup = new BooleanQuery.Builder();
        var filter = BooleanClause.Occur.FILTER;
        lookup.add(new TermQuery(new Term("owner", key)), filter);
        lookup.add(new TermQuery(new Term("source", source)), filter);
        lookup.add(new TermQuery(new Term("ordinal", Integer.toString(n))), filter);
        if (file != null) { lookup.add(new TermQuery(new Term("file", file)), filter); }
        try {
            var hit = searcher.search(lookup.build(), 1).scoreDocs[0];
            var doc = searcher.storedFields().document(hit.doc);
            return new Passage(doc.get(source), doc.get("breadcrumb"), n, count, n + 1 < count ? n + 1 : null);
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }

    /** Counts the complete match set before paging; reads stored identity fields only. */
    public SenderSummary senders(String query, SearchField field, String folderKey, DateRange range, String from,
                                 boolean byDomain, int offset, int limit) {
        if (offset < 0 || limit < 1) { throw new IllegalArgumentException("Invalid offset or limit"); }
        try {
            var matches = matches(query, field, folderKey, range, from);
            var groups = matches.groups;
            var identities = matches.identities;
            var all = new SenderCounts();
            int withoutSender = 0;
            int undated = 0;
            Map<String, SenderCounts> bySender = new HashMap<>();
            for (var group : groups) {
                var first = identities.get(group.getFirst());
                Long date = date(first);
                all.addMessage(date);
                if (date == null) { undated++; }
                String sender = senderAddress(first.get("from"));
                if (sender == null) { withoutSender++; continue; }
                var counts = bySender.computeIfAbsent(byDomain ? sender.substring(sender.lastIndexOf('@') + 1) : sender,
                        ignored -> new SenderCounts());
                counts.addMessage(date);
                for (String member : group) {
                    var copy = identities.get(member);
                    String ref = copy.get("ref");
                    counts.folders.computeIfAbsent(ref.substring(0, ref.indexOf('/')), ignored -> new SenderCounts())
                            .addMessage(date(copy));
                }
            }
            var senders = bySender.entrySet().stream()
                    .map(entry -> entry.getValue().sender(entry.getKey()))
                    .sorted(Comparator.comparingInt(SenderSummary.Sender::messages).reversed()
                            .thenComparing(SenderSummary.Sender::sender))
                    .toList();
            int total = senders.size();
            var page = offset >= total ? List.<SenderSummary.Sender>of()
                    : senders.subList(offset, (int) Math.min(total, (long) offset + limit));
            return new SenderSummary(groups.size(), withoutSender, undated, instant(all.earliest), instant(all.latest),
                    total, List.copyOf(page));
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }

    private static final class SenderCounts {
        private int messages;
        private Long earliest;
        private Long latest;
        private final Map<String, SenderCounts> folders = new HashMap<>();

        void addMessage(Long date) {
            messages++;
            if (date == null) { return; }
            earliest = earliest == null ? date : Math.min(earliest, date);
            latest = latest == null ? date : Math.max(latest, date);
        }

        SenderSummary.Sender sender(String name) {
            var counts = folders.entrySet().stream()
                    .map(entry -> new SenderSummary.FolderCount(entry.getKey(), entry.getValue().messages,
                            instant(entry.getValue().earliest), instant(entry.getValue().latest)))
                    .sorted(Comparator.comparingInt(SenderSummary.FolderCount::count).reversed()
                            .thenComparing(SenderSummary.FolderCount::folderKey))
                    .toList();
            return new SenderSummary.Sender(name, messages, instant(earliest), instant(latest), counts);
        }
    }

    private static Instant instant(Long millis) {
        return millis == null ? null : Instant.ofEpochMilli(millis);
    }

    /** The address of one displayed sender, lowercased; null for several senders or no address. */
    private static String senderAddress(String from) {
        if (from == null || SEVERAL_SENDERS.matcher(from).find()) { return null; }
        var matcher = SENDER.matcher(from.strip());
        if (!matcher.matches()) { return null; }
        String address = matcher.group(1) != null ? matcher.group(1) : matcher.group(2);
        return address.toLowerCase(Locale.ROOT);
    }

    private Query parseText(String query, SearchField field) {
        // Phrase and whitespace syntax only; fuzzy and wildcard operators are not enabled.
        boolean fullAddress = isFullAddress(query);
        var parser = new SimpleQueryParser(analyzer,
                field.fields().stream()
                        .filter(name -> !fullAddress || !Set.of("fromName", "toName", "ccName").contains(name))
                        .collect(Collectors.toMap(name -> name, name -> 1.0f)),
                SimpleQueryParser.PHRASE_OPERATOR | SimpleQueryParser.WHITESPACE_OPERATOR);
        parser.setDefaultOperator(BooleanClause.Occur.MUST);
        return parser.parse(query);
    }

    private static Query filtered(Query base, String folderKey, DateRange range) {
        return filtered(base, folderKey, range, null, true);
    }

    private static Query filtered(Query base, String folderKey, DateRange range, String from, boolean messagesOnly) {
        var builder = new BooleanQuery.Builder().add(base, BooleanClause.Occur.MUST);
        if (messagesOnly) { builder.add(MailIndex.MESSAGES, BooleanClause.Occur.FILTER); }
        if (from != null) {
            // Address fields hold one lowercased complete address per term.
            String address = from.strip().toLowerCase(Locale.ROOT);
            Query sender = new TermQuery(new Term("fromAddress", address));
            if (!messagesOnly) {
                sender = new BooleanQuery.Builder().add(sender, BooleanClause.Occur.SHOULD)
                        .add(new TermQuery(new Term("chunkSender", address)), BooleanClause.Occur.SHOULD).build();
            }
            builder.add(sender, BooleanClause.Occur.FILTER);
        }
        if (folderKey != null) {
            Query folder = new PrefixQuery(new Term("ref", folderKey + "/"));
            if (!messagesOnly) {
                folder = new BooleanQuery.Builder().add(folder, BooleanClause.Occur.SHOULD)
                        .add(NumericDocValuesField.newSlowExactQuery("chunkFolder", MailIndex.folderNumber(folderKey)),
                                BooleanClause.Occur.SHOULD).build();
            }
            builder.add(folder, BooleanClause.Occur.FILTER);
        }
        if (range.present()) {
            long lower = range.since() == null ? Long.MIN_VALUE : range.since().toEpochMilli();
            long upper = range.until() == null ? Long.MAX_VALUE : range.until().toEpochMilli();
            Query dates = range.until() != null && upper == Long.MIN_VALUE
                    ? new MatchNoDocsQuery() : LongPoint.newRangeQuery("date", lower, range.until() == null ? upper : upper - 1);
            builder.add(dates, BooleanClause.Occur.FILTER);
        }
        return builder.build();
    }

    private static Sort dateSort() {
        var date = new SortField("date", SortField.Type.LONG, true);
        date.setMissingValue(Long.MIN_VALUE);
        return new Sort(date, new SortField("keySort", SortField.Type.STRING));
    }

    public List<MessageCard> cards(String folderKey, int offset, int limit) {
        return cards(folderKey, offset, limit, DateRange.parse(null, null)).cards();
    }

    public record CardPage(int total, List<MessageCard> cards) { }

    public CardPage cards(String folderKey, int offset, int limit, DateRange range) {
        if (offset < 0 || limit < 1) { throw new IllegalArgumentException("Invalid offset or limit"); }
        Query query = filtered(new MatchAllDocsQuery(), folderKey, range);
        try {
            int total = searcher.count(query);
            if (offset >= total) { return new CardPage(total, List.of()); }
            int size = (int) Math.min(total, (long) offset + limit);
            var hits = searcher.search(query, size, dateSort()).scoreDocs;
            List<MessageCard> cards = new ArrayList<>();
            for (int i = offset; i < hits.length; i++) {
                cards.add(card(searcher.storedFields().document(hits[i].doc)));
            }
            return new CardPage(total, List.copyOf(cards));
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }

    /** Finds the complete header component before paging, using only this committed snapshot. */
    public ThreadResults thread(String key, int offset, int limit) {
        if (offset < 0 || limit < 1) { throw new IllegalArgumentException("Invalid offset or limit"); }
        try {
            Map<String, Integer> documents = new HashMap<>();
            Map<String, Document> identities = new HashMap<>();
            Map<String, Set<String>> keyIds = new HashMap<>();
            Map<String, Set<String>> idKeys = new HashMap<>();
            for (var leaf : reader.leaves()) {
                var live = leaf.reader().getLiveDocs();
                var fields = leaf.reader().storedFields();
                var messages = leaf.reader().postings(MailIndex.MESSAGES.getTerm());
                if (messages == null) { continue; }
                for (int i = messages.nextDoc(); i != Integer.MAX_VALUE; i = messages.nextDoc()) {
                    if (live != null && !live.get(i)) { continue; }
                    var doc = fields.document(i, THREAD_FIELDS);
                    String localKey = doc.get("key");
                    documents.put(localKey, leaf.docBase + i);
                    identities.put(localKey, doc);
                    Set<String> ids = new HashSet<>();
                    String own = doc.get("messageId");
                    if (own != null && HEADER_ID.matcher(own.strip()).matches()) { ids.add(own.strip()); }
                    ids.addAll(replyIds(doc.get("inReplyTo")));
                    // MIME stores References as whitespace-separated values; retain bracket context across them.
                    ids.addAll(replyIds(String.join(" ", doc.getValues("references"))));
                    keyIds.put(localKey, ids);
                    for (String id : ids) { idKeys.computeIfAbsent(id, ignored -> new HashSet<>()).add(localKey); }
                }
            }
            if (!documents.containsKey(key)) {
                throw new IllegalArgumentException("Message is not indexed; use listMessages");
            }
            Set<String> component = new HashSet<>();
            Set<String> visitedIds = new HashSet<>();
            var pending = new ArrayDeque<String>();
            component.add(key);
            pending.add(key);
            while (!pending.isEmpty()) {
                for (String id : keyIds.get(pending.removeFirst())) {
                    if (!visitedIds.add(id)) { continue; }
                    for (String linked : idKeys.get(id)) {
                        if (component.add(linked)) { pending.addLast(linked); }
                    }
                }
            }
            var ordered = component.stream().sorted(Comparator
                    .comparing((String member) -> date(identities.get(member)), Comparator.nullsLast(Comparator.naturalOrder()))
                    .thenComparing(Comparator.naturalOrder())).toList();
            var groups = groups(ordered, identities);
            int total = groups.size();
            if (offset >= total) { return new ThreadResults(total, List.of()); }
            int end = (int) Math.min(total, (long) offset + limit);
            List<MessageCard> cards = new ArrayList<>();
            Map<String, List<MessageCopy>> copies = new HashMap<>();
            var fields = searcher.storedFields();
            for (var group : groups.subList(offset, end)) {
                String member = group.getFirst();
                cards.add(card(fields.document(documents.get(member), CARD_FIELDS)));
                if (group.size() > 1) { copies.put(member, copies(group, identities)); }
            }
            return new ThreadResults(total, List.copyOf(cards), Map.copyOf(copies));
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }

    private record CopyIdentity(String messageId, long date, String from, String subject) { }

    private static CopyIdentity copyIdentity(Document doc) {
        String id = doc.get("messageId");
        Long date = date(doc);
        String from = doc.get("from");
        String subject = doc.get("subject");
        if (id == null || !HEADER_ID.matcher(id.strip()).matches() || date == null
                || from == null || from.isBlank() || subject == null || subject.isBlank()) { return null; }
        return new CopyIdentity(id.strip(), date, from, subject);
    }

    private static Long date(Document doc) {
        var field = doc.getField("date");
        return field == null ? null : field.numericValue().longValue();
    }

    /** Keeps the first member as representative and preserves the caller's ordering. */
    private static List<List<String>> groups(List<String> ordered, Map<String, Document> identities) {
        List<List<String>> groups = new ArrayList<>();
        Map<CopyIdentity, List<String>> byIdentity = new HashMap<>();
        for (String key : ordered) {
            var identity = copyIdentity(identities.get(key));
            var group = identity == null ? null : byIdentity.get(identity);
            if (group == null) {
                group = new ArrayList<>();
                groups.add(group);
                if (identity != null) { byIdentity.put(identity, group); }
            }
            group.add(key);
        }
        return groups;
    }

    private static List<MessageCopy> copies(List<String> group, Map<String, Document> identities) {
        return group.stream().skip(1).map(key -> {
            String ref = identities.get(key).get("ref");
            return new MessageCopy(key, ref.substring(0, ref.indexOf('/')));
        }).toList();
    }

    private static Set<String> replyIds(String header) {
        Set<String> ids = new HashSet<>();
        if (header == null) { return ids; }
        int depth = 0;
        int start = 0;
        boolean nested = false;
        for (int i = 0; i < header.length(); i++) {
            char c = header.charAt(i);
            if (c == '<') {
                if (depth == 0) { start = i; nested = false; }
                else { nested = true; }
                depth++;
            } else if (c == '>' && depth > 0 && --depth == 0 && !nested) {
                String candidate = header.substring(start, i + 1);
                if (HEADER_ID.matcher(candidate).matches()) { ids.add(candidate); }
            }
        }
        return ids;
    }

    public static boolean isFullAddress(String query) {
        return FULL_ADDRESS.matcher(query.strip()).matches();
    }

    private static MessageCard card(Document doc) {
        var storedDate = doc.getField("date");
        String names = doc.get("attachmentNames");
        String ref = doc.get("ref");
        return new MessageCard(doc.get("key"), ref.substring(0, ref.indexOf('/')),
                storedDate == null ? null : Instant.ofEpochMilli(storedDate.numericValue().longValue()),
                doc.get("from"), doc.get("subject"), names != null && !names.isEmpty(), doc.get("state"),
                doc.get("read") == null ? null : Boolean.valueOf(doc.get("read")),
                doc.get("flagged") == null ? null : Boolean.valueOf(doc.get("flagged")),
                MailIndex.splitLabels(doc.get("labels")));
    }

    @Override public void close() {
        try {
            try { reader.close(); }
            finally {
                try { directory.close(); }
                finally { if (!forms.empty()) { analyzer.close(); } }
            }
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }
}
