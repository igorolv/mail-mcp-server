package mail.mcp.index;

import mail.mcp.model.Address;
import mail.mcp.model.MailChunk;
import mail.mcp.model.MailMessage;
import mail.mcp.model.MessageMeta;
import mail.mcp.store.MessageStore;
import org.apache.lucene.document.Document;
import org.apache.lucene.document.Field;
import org.apache.lucene.document.KnnFloatVectorField;
import org.apache.lucene.document.LongPoint;
import org.apache.lucene.document.NumericDocValuesField;
import org.apache.lucene.document.SortedDocValuesField;
import org.apache.lucene.document.StoredField;
import org.apache.lucene.document.StringField;
import org.apache.lucene.document.TextField;
import org.apache.lucene.index.DirectoryReader;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.index.Term;
import org.apache.lucene.index.VectorSimilarityFunction;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.PrefixQuery;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.store.FSDirectory;
import org.apache.lucene.store.LockObtainFailedException;
import org.apache.lucene.util.BytesRef;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.IntConsumer;
import java.util.stream.Collectors;

/** Derived catalog for one connection, owned by the process holding Lucene's write lock. */
public final class MailIndex implements AutoCloseable {
    public static final String SCHEMA = "6";
    public static final String VECTOR_FIELD = "vector";
    public static final String VECTOR_VERSION = "vectorVersion";
    static final TermQuery MESSAGES = new TermQuery(new Term("type", "MESSAGE"));
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** The committed vector version or chunk size does not match the selected configuration. */
    public static final class SettingsMismatchException extends IllegalStateException {
        SettingsMismatchException(String message) { super(message); }
    }

    public record Catalog(MailMessage message, Map<String, Integer> counts) {
        public int count(String file) { return counts.getOrDefault(file == null ? "" : file, 0); }
    }

    static Catalog catalog(Document document) {
        return JSON.readValue(document.get("catalog"), Catalog.class);
    }

    private final FSDirectory directory;
    private final IndexWriter writer;
    // Schema 6 predates configurable splitting. Older commits without chunkMaxChars used 16,000.
    private static final int LEGACY_CHUNK_CHARS = 16_000;
    private static final int DEFAULT_CHUNK_CHARS = 4_096;
    private static final String CHUNK_CHARS = "chunkMaxChars";

    private MailIndex(FSDirectory directory, IndexWriter writer) {
        this.directory = directory;
        this.writer = writer;
    }

    /**
     * Checks an existing current index's settings without creating or locking anything.
     * A lexical configuration passes null; an existing index's mismatch throws.
     */
    public static void requireCompatible(Path connectionDir, String expectedVectorVersion, int maxChars) {
        Path path = connectionDir.resolve("index");
        if (!Files.isDirectory(path)) { return; }
        try (FSDirectory directory = FSDirectory.open(path)) {
            if (!DirectoryReader.indexExists(directory)) { return; }
            try (var reader = DirectoryReader.open(directory)) {
                Map<String, String> data = reader.getIndexCommit().getUserData();
                if (current(data)) { checkSettings(data, expectedVectorVersion, maxChars); }
            }
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }

    public static MailIndex openWriter(Path connectionDir) {
        return openWriter(connectionDir, false, null);
    }

    public static MailIndex openWriter(Path connectionDir, boolean recreate) {
        return openWriter(connectionDir, recreate, null);
    }

    public static MailIndex openWriter(Path connectionDir, boolean recreate, String expectedVectorVersion) {
        return openWriter(connectionDir, recreate, expectedVectorVersion, DEFAULT_CHUNK_CHARS);
    }

    /** Changes to chunk size or vector version require explicit reindexing. */
    public static MailIndex openWriter(Path connectionDir, boolean recreate, String expectedVectorVersion, int maxChars) {
        try {
            Path path = Files.createDirectories(connectionDir.resolve("index"));
            FSDirectory directory = FSDirectory.open(path);
            try {
                boolean current = false;
                if (DirectoryReader.indexExists(directory)) {
                    try (var reader = DirectoryReader.open(directory)) {
                        Map<String, String> data = reader.getIndexCommit().getUserData();
                        current = current(data);
                        if (current && !recreate) { checkSettings(data, expectedVectorVersion, maxChars); }
                    }
                }
                var analyzer = MailAnalyzers.analyzer();
                var config = new IndexWriterConfig(analyzer);
                if (recreate || !current) { config.setOpenMode(IndexWriterConfig.OpenMode.CREATE); }
                var writer = new IndexWriter(directory, config);
                var data = new HashMap<String, String>();
                data.put("schema", SCHEMA);
                if (expectedVectorVersion != null) { data.put(VECTOR_VERSION, expectedVectorVersion); }
                if (maxChars != LEGACY_CHUNK_CHARS) { data.put(CHUNK_CHARS, Integer.toString(maxChars)); }
                writer.setLiveCommitData(data.entrySet());
                return new MailIndex(directory, writer);
            } catch (IOException | RuntimeException e) {
                try { directory.close(); }
                catch (IOException closeError) { e.addSuppressed(closeError); }
                if (e instanceof LockObtainFailedException) { throw new IndexLockedException(); }
                throw e;
            }
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }

    /**
     * Whether some process holds this connection's write lock. It takes the lock and releases it at
     * once, so a writer opening in that instant fails once with {@link IndexLockedException}. A lock
     * held by this JVM, or a lock that cannot be checked, counts as held.
     */
    public static boolean writerActive(Path connectionDir) {
        Path path = connectionDir.resolve("index");
        if (!Files.isDirectory(path)) { return false; }
        try (FSDirectory directory = FSDirectory.open(path);
             var lock = directory.obtainLock(IndexWriter.WRITE_LOCK_NAME)) {
            return false;
        } catch (IOException e) { return true; }
    }

    public void put(MessageMeta meta, MailMessage message, List<MailChunk> chunks) {
        put(meta, message, chunks, null);
    }

    /** @param vectors one vector per chunk in order, or null to publish all chunks without vectors */
    public void put(MessageMeta meta, MailMessage message, List<MailChunk> chunks, List<float[]> vectors) {
        if (vectors != null && vectors.size() != chunks.size()) {
            throw new IllegalArgumentException("One vector per chunk is required");
        }
        var counts = new HashMap<String, Integer>();
        var documents = new ArrayList<Document>();
        var order = new HashMap<String, Integer>();
        if (message != null) {
            for (var attachment : message.attachments()) { order.put(attachment.file(), order.size()); }
        }
        for (int chunkIndex = 0; chunkIndex < chunks.size(); chunkIndex++) {
            var chunk = chunks.get(chunkIndex);
            counts.merge(chunk.file() == null ? "" : chunk.file(), 1, Integer::sum);
            var doc = new Document();
            doc.add(new StringField("type", "CHUNK", Field.Store.NO));
            doc.add(new StringField("owner", meta.key(), Field.Store.YES));
            doc.add(new SortedDocValuesField("keySort", new BytesRef(meta.key())));
            doc.add(new NumericDocValuesField("chunkFolder", folderNumber(meta.folderKey())));
            String source = chunk.file() == null ? "body" : "attachmentText";
            doc.add(new StringField("source", source, Field.Store.YES));
            doc.add(new StringField("ordinal", Integer.toString(chunk.ordinal()), Field.Store.YES));
            text(doc, source, chunk.text());
            unstoredText(doc, source + "_en", chunk.text());
            text(doc, "breadcrumb", chunk.breadcrumb());
            unstoredText(doc, "breadcrumb_en", chunk.breadcrumb());
            if (message != null) {
                unstoredText(doc, "subject", message.subject());
                unstoredText(doc, "subject_en", message.subject());
                for (var address : message.from()) {
                    if (address.address() != null) {
                        doc.add(new StringField("chunkSender", address.address().toLowerCase(java.util.Locale.ROOT), Field.Store.NO));
                    }
                }
                if (message.date() != null) {
                    long date = message.date().toEpochMilli();
                    doc.add(new LongPoint("date", date));
                    doc.add(new NumericDocValuesField("date", date));
                }
            }
            if (chunk.file() != null) {
                int position = order.get(chunk.file());
                var attachment = message.attachments().get(position);
                String name = attachment.name() == null || attachment.name().isBlank() ? chunk.file() : attachment.name();
                doc.add(new StringField("file", chunk.file(), Field.Store.YES));
                doc.add(new StoredField("position", position));
                unstoredText(doc, "attachmentName", name);
                unstoredText(doc, "attachmentFile", name);
            }
            if (vectors != null && vectors.get(chunkIndex) != null) {
                float[] vector = vectors.get(chunkIndex);
                if (vector.length == 0) { throw new IllegalArgumentException("Empty vector"); }
                for (float value : vector) {
                    if (!Float.isFinite(value)) { throw new IllegalArgumentException("Non-finite vector"); }
                }
                doc.add(new KnnFloatVectorField(VECTOR_FIELD, vector, VectorSimilarityFunction.COSINE));
            }
            documents.add(doc);
        }
        documents.addFirst(messageDocument(meta, new Catalog(message, counts)));
        try { writer.updateDocuments(new Term("owner", meta.key()), documents); }
        catch (IOException e) { throw new UncheckedIOException(e); }
    }

    static long folderNumber(String key) { return Long.parseLong(key.substring(1)); }

    /** Update chunks first so an interruption leaves the old MESSAGE for reconciliation. */
    public void updateMetadata(MessageMeta meta) {
        var key = new Term("key", meta.key());
        try (var reader = DirectoryReader.open(writer)) {
            var searcher = new IndexSearcher(reader);
            var previous = searcher.storedFields().document(searcher.search(new TermQuery(key), 1).scoreDocs[0].doc);
            var catalog = catalog(previous);
            var replacement = messageDocument(meta, catalog);
            if (!catalog.counts().isEmpty() && !previous.get("ref").startsWith(meta.folderKey() + "/")) {
                writer.updateNumericDocValue(new Term("owner", meta.key()), "chunkFolder", folderNumber(meta.folderKey()));
            }
            writer.updateDocument(key, replacement);
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }

    private static Document messageDocument(MessageMeta meta, Catalog catalog) {
        var message = catalog.message();
        Document document = new Document();
        document.add(new StringField("type", "MESSAGE", Field.Store.NO));
        document.add(new StringField("owner", meta.key(), Field.Store.YES));
        document.add(new StoredField("catalog", JSON.writeValueAsString(catalog)));
        document.add(new StringField("key", meta.key(), Field.Store.YES));
        document.add(new SortedDocValuesField("keySort", new BytesRef(meta.key())));
        document.add(new StringField("ref", meta.folderKey() + "/" + meta.ref(), Field.Store.YES));
        document.add(new StringField("folder", meta.folder(), Field.Store.YES));
        document.add(new StringField("state", meta.state().id(), Field.Store.YES));
        if (meta.read() != null) { document.add(new StringField("read", meta.read().toString(), Field.Store.YES)); }
        if (meta.flagged() != null) { document.add(new StringField("flagged", meta.flagged().toString(), Field.Store.YES)); }
        if (meta.error() != null) { document.add(new StoredField("error", meta.error())); }
        // Move matching finds copies by the source-reported Message-ID too (Д30); additive, no schema change:
        // documents written before it are found by the parsed header only.
        if (meta.fingerprint() != null && meta.fingerprint().messageId() != null) {
            document.add(new StringField("fingerprintId", meta.fingerprint().messageId(), Field.Store.NO));
        }
        // Provider identity and mailbox labels (Д7): reuse by stableId, labels shown in cards and searchable.
        if (meta.stableId() != null) {
            document.add(new StringField("stableId", meta.stableId(), Field.Store.YES));
        }
        if (meta.labels() != null) {
            document.add(new StoredField("labels", String.join("\n", meta.labels())));
            meta.labels().forEach(label -> unstoredText(document, "label", label));
        }
        if (message != null) {
            if (message.date() != null) {
                long date = message.date().toEpochMilli();
                document.add(new LongPoint("date", date));
                document.add(new StoredField("date", date));
                document.add(new NumericDocValuesField("date", date));
            }
            text(document, "subject", message.subject());
            unstoredText(document, "subject_en", message.subject());
            addresses(document, "from", message.from());
            addresses(document, "to", message.to());
            addresses(document, "cc", message.cc());
            if (message.messageId() != null) {
                document.add(new StringField("messageId", message.messageId(), Field.Store.YES));
            }
            if (message.inReplyTo() != null) {
                document.add(new StringField("inReplyTo", message.inReplyTo(), Field.Store.YES));
            }
            message.references().forEach(id -> document.add(new StringField("references", id, Field.Store.YES)));
            document.add(new StoredField("attachmentNames", message.attachments().stream()
                    .map(a -> a.name() == null ? a.file() : a.name()).collect(Collectors.joining("\n"))));
            message.attachments().forEach(a -> {
                String name = a.name() == null ? a.file() : a.name();
                unstoredText(document, "attachmentName", name);
                unstoredText(document, "attachmentFile", name);
            });
        }
        return document;
    }

    private static void text(Document document, String field, String value) {
        if (value != null) { document.add(new TextField(field, value, Field.Store.YES)); }
    }

    private static void unstoredText(Document document, String field, String value) {
        if (value != null) { document.add(new TextField(field, value, Field.Store.NO)); }
    }

    private static void addresses(Document document, String field, List<Address> addresses) {
        document.add(new StoredField(field, addresses.stream().map(Address::display).collect(Collectors.joining(", "))));
        addresses.forEach(address -> {
            unstoredText(document, field + "Address", address.address());
            unstoredText(document, field + "Name", address.name());
        });
    }

    public void delete(String key) {
        try { writer.deleteDocuments(new Term("owner", key)); }
        catch (IOException e) { throw new UncheckedIOException(e); }
    }

    public void commit() {
        try { writer.commit(); }
        catch (IOException e) { throw new UncheckedIOException(e); }
    }

    static boolean current(Map<String, String> data) {
        // Older indexes built with custom stems must be rebuilt with standard analysis.
        return SCHEMA.equals(data.get("schema")) && !data.containsKey("wordForms");
    }

    private static void checkSettings(Map<String, String> data, String expected, int maxChars) {
        String stored = data.get(VECTOR_VERSION);
        if (!Objects.equals(stored, expected)) {
            throw new SettingsMismatchException(mismatch(stored, expected));
        }
        String previous = data.getOrDefault(CHUNK_CHARS, Integer.toString(LEGACY_CHUNK_CHARS));
        if (!previous.equals(Integer.toString(maxChars))) {
            throw new SettingsMismatchException("Index chunk size is " + previous + ", configured size is "
                    + maxChars + ". Run 'mail-reindex <connection>' to rebuild it");
        }
    }

    private static String mismatch(String stored, String expected) {
        String actual = stored == null ? "without vectors" : "with vector version '" + stored + "'";
        String wanted = expected == null ? "lexical search without vectors"
                : "vector version '" + expected + "'";
        return "The index was built " + actual + " but this configuration expects " + wanted
                + "; run 'mail-reindex <connection>' in a terminal to rebuild it";
    }

    public Set<String> keys() {
        try (var reader = DirectoryReader.open(writer)) {
            var searcher = new IndexSearcher(reader);
            Set<String> keys = new HashSet<>();
            for (var hit : searcher.search(MESSAGES, Math.max(1, searcher.count(MESSAGES))).scoreDocs) {
                keys.add(searcher.storedFields().document(hit.doc, Set.of("key")).get("key"));
            }
            return keys;
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }

    public Map<String, String> folderRefs(String folderKey) {
        String prefix = folderKey + "/";
        try (var reader = DirectoryReader.open(writer)) {
            var searcher = new IndexSearcher(reader);
            Map<String, String> refs = new HashMap<>();
            var query = new PrefixQuery(new Term("ref", prefix));
            for (var hit : searcher.search(query, Math.max(1, searcher.count(query))).scoreDocs) {
                Document document = searcher.storedFields().document(hit.doc, Set.of("ref", "key"));
                refs.put(document.get("ref").substring(prefix.length()), document.get("key"));
            }
            return refs;
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }

    /**
     * Remote observations stored in the documents of one folder, by remote ref. Lets a sync compare
     * fresh observations without reading every meta.json (docs/decisions.md, Д30).
     */
    public Map<String, IndexedObservation> folderObservations(String folderKey) {
        String prefix = folderKey + "/";
        try (var reader = DirectoryReader.open(writer)) {
            var searcher = new IndexSearcher(reader);
            Map<String, IndexedObservation> observations = new HashMap<>();
            var query = new PrefixQuery(new Term("ref", prefix));
            for (var hit : searcher.search(query, Math.max(1, searcher.count(query))).scoreDocs) {
                Document document = searcher.storedFields().document(hit.doc,
                        Set.of("ref", "key", "read", "flagged", "labels", "stableId"));
                observations.put(document.get("ref").substring(prefix.length()), new IndexedObservation(
                        document.get("key"), flag(document.get("read")), flag(document.get("flagged")),
                        splitLabels(document.get("labels")), document.get("stableId")));
            }
            return observations;
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }

    /** Keys of documents with this provider stableId; a term lookup like {@link #keysByMessageId}. */
    public Set<String> keysByStableId(String stableId) {
        try (var reader = DirectoryReader.open(writer)) {
            var searcher = new IndexSearcher(reader);
            Set<String> keys = new HashSet<>();
            var query = new org.apache.lucene.search.TermQuery(new Term("stableId", stableId));
            for (var hit : searcher.search(query, Math.max(1, searcher.count(query))).scoreDocs) {
                keys.add(searcher.storedFields().document(hit.doc, Set.of("key")).get("key"));
            }
            return keys;
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }

    private static Boolean flag(String stored) { return stored == null ? null : Boolean.valueOf(stored); }

    /** The stored labels value: null when unknown, empty when the message has no labels. */
    static List<String> splitLabels(String stored) {
        return stored == null ? null : stored.isEmpty() ? List.of() : List.of(stored.split("\n"));
    }

    /** Keys of documents whose parsed or source-reported Message-ID equals the value exactly. */
    public Set<String> keysByMessageId(String messageId) {
        try (var reader = DirectoryReader.open(writer)) {
            var searcher = new IndexSearcher(reader);
            Set<String> keys = new HashSet<>();
            var query = new org.apache.lucene.search.BooleanQuery.Builder()
                    .add(new org.apache.lucene.search.TermQuery(new Term("messageId", messageId)),
                            org.apache.lucene.search.BooleanClause.Occur.SHOULD)
                    .add(new org.apache.lucene.search.TermQuery(new Term("fingerprintId", messageId)),
                            org.apache.lucene.search.BooleanClause.Occur.SHOULD)
                    .build();
            for (var hit : searcher.search(query, Math.max(1, searcher.count(query))).scoreDocs) {
                keys.add(searcher.storedFields().document(hit.doc, Set.of("key")).get("key"));
            }
            return keys;
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }

    /** Full check: what an offline rebuild or an interrupted sync needs. */
    public List<String> reconcile(MessageStore store) {
        return reconcile(store, true);
    }

    /**
     * Brings the index in line with the message directories and returns keys to (re)index.
     *
     * @param checkMetadata true after an interrupted or failed run, or offline: also removes directories
     *                      without meta.json and compares every meta.json with its document (folder, ref,
     *                      read/star, labels, stableId). False after a completed run: only directory and document keys are
     *                      compared, without opening any meta.json (docs/decisions.md, Д30)
     */
    public List<String> reconcile(MessageStore store, boolean checkMetadata) {
        return reconcile(store, checkMetadata, count -> { });
    }

    /** Progress of a bounded scan inside reconciliation. */
    @FunctionalInterface
    public interface ReconcileProgress {
        void accept(int completed, int total);
    }

    /** @param checked running count of documents compared with their meta.json; called only when checkMetadata is true */
    public List<String> reconcile(MessageStore store, boolean checkMetadata, IntConsumer checked) {
        return reconcile(store, checkMetadata, (done, total) -> { if (done > 0) { checked.accept(done); } }, new HashSet<>());
    }

    /** Existing entries needing metadata replacement are also collected in changedKeys. */
    public List<String> reconcile(MessageStore store, boolean checkMetadata, ReconcileProgress checked, Set<String> changedKeys) {
        Set<String> diskKeys = new HashSet<>(store.keys());
        if (!checkMetadata) {
            Set<String> indexedKeys = keys();
            for (String key : indexedKeys) {
                if (!diskKeys.contains(key)) { delete(key); }
            }
            return diskKeys.stream().filter(key -> !indexedKeys.contains(key) && store.hasMeta(key)).sorted().toList();
        }
        for (String key : Set.copyOf(diskKeys)) {
            if (!store.hasMeta(key)) {
                store.delete(key);
                diskKeys.remove(key);
            }
        }
        Set<String> indexedKeys = new HashSet<>();
        try (var reader = DirectoryReader.open(writer)) {
            var searcher = new IndexSearcher(reader);
            int totalIndexed = searcher.count(MESSAGES);
            if (totalIndexed > 0) { checked.accept(0, totalIndexed); }
            for (var hit : searcher.search(MESSAGES, Math.max(1, totalIndexed)).scoreDocs) {
                var document = searcher.storedFields().document(hit.doc);
                String key = document.get("key");
                indexedKeys.add(key);
                if (diskKeys.contains(key)) {
                    var meta = store.readMeta(key).orElseThrow();
                    if (!(meta.folderKey() + "/" + meta.ref()).equals(document.get("ref"))
                            || !meta.folder().equals(document.get("folder"))
                            || !java.util.Objects.equals(meta.read() == null ? null : meta.read().toString(), document.get("read"))
                            || !java.util.Objects.equals(meta.flagged() == null ? null : meta.flagged().toString(), document.get("flagged"))
                            || !java.util.Objects.equals(labels(meta), document.get("labels"))
                            || !java.util.Objects.equals(meta.stableId(), document.get("stableId"))) { changedKeys.add(key); }
                }
                checked.accept(indexedKeys.size(), totalIndexed);
            }
        } catch (IOException e) { throw new UncheckedIOException(e); }
        for (String key : indexedKeys) {
            if (!diskKeys.contains(key)) { delete(key); }
        }
        return diskKeys.stream().filter(key -> !indexedKeys.contains(key) || changedKeys.contains(key)).sorted().toList();
    }

    /** The stored labels field of a message, or null when its labels are unknown. */
    private static String labels(MessageMeta meta) {
        return meta.labels() == null ? null : String.join("\n", meta.labels());
    }

    @Override public void close() {
        try {
            try { writer.close(); }
            finally { directory.close(); }
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }
}
