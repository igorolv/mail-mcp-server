package mail.mcp.sync;

import mail.mcp.TestSettings;
import mail.mcp.config.JsonConfig;
import mail.mcp.embedding.EmbeddingService;
import mail.mcp.embedding.TestEmbeddings;
import mail.mcp.index.MailIndex;
import mail.mcp.index.MailIndexReader;
import mail.mcp.index.SearchField;
import mail.mcp.model.DateRange;
import mail.mcp.model.FolderProgress;
import mail.mcp.model.LocalFolder;
import mail.mcp.model.MessageFingerprint;
import mail.mcp.model.MessageMeta;
import mail.mcp.model.MessageState;
import mail.mcp.model.SyncStatus;
import mail.mcp.source.Downloaded;
import mail.mcp.source.FolderChanges;
import mail.mcp.source.MailSource;
import mail.mcp.source.RemoteFolder;
import mail.mcp.source.imap.ImapException;
import mail.mcp.store.MessageStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.module.SimpleModule;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SyncRunnerTest {
    private static final MessageFingerprint IDENTITY = new MessageFingerprint("<move@example.com>", 987654L,
            Instant.parse("2026-10-25T12:00:00Z"), "Sender@example.com", "Exact decoded subject");
    @TempDir Path connectionDir;
    private FakeMailSource source = new FakeMailSource();

    private MessageStore store() {
        return new MessageStore(connectionDir, new JsonConfig().mailMcpObjectMapper());
    }

    private MessageProcessor processor() {
        return new MessageProcessor(store(), new mail.mcp.convert.Pandoc("pandoc"), TestSettings.INDEXING);
    }

    private List<FolderProgress> run() {
        List<FolderProgress> progress = new ArrayList<>();
        try (var index = MailIndex.openWriter(connectionDir)) {
            new SyncRunner(store(), index, source, processor()).run(progress::add);
        }
        return progress;
    }

    private Map<String, String> refs(String folderKey) {
        try (var index = MailIndex.openWriter(connectionDir)) { return index.folderRefs(folderKey); }
    }

    private Map<String, String> refs(String folderKey, String vectorVersion) {
        try (var index = MailIndex.openWriter(connectionDir, false, vectorVersion)) {
            return index.folderRefs(folderKey);
        }
    }

    private static String[] messageRefs(int count) {
        return IntStream.rangeClosed(1, count).mapToObj(String::valueOf).toArray(String[]::new);
    }

    private String seedMove(boolean reverse) throws Exception {
        source = new FakeMailSource();
        if (reverse) { source.putFolder("b", "B", "7"); }
        source.putFolder("a", "A", "7", "1");
        if (!reverse) { source.putFolder("b", "B", "7"); }
        source.fingerprint("a", "1", IDENTITY);
        source.putMime("a", "1", ("MIME-Version: 1.0\r\nSubject: Saved subject\r\n"
                + "Content-Type: multipart/mixed; boundary=parts\r\n\r\n"
                + "--parts\r\nContent-Type: text/plain\r\n\r\nSaved body\r\n"
                + "--parts\r\nContent-Type: text/plain\r\nContent-Disposition: attachment; filename=one.txt\r\n\r\n"
                + "Saved attachment\r\n--parts--\r\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        run();
        String key = refs(reverse ? "f2" : "f1").get("1");
        source.resetCounts();
        return key;
    }

    private void moveRemote() {
        source.putFolder("a", "A", "7");
        source.putFolder("b", "B", "7", "2");
        source.fingerprint("b", "2", IDENTITY);
    }

    private Map<String, String> content(String key) throws Exception {
        var directory = store().messageDir(key);
        var result = new java.util.TreeMap<String, String>();
        try (var files = Files.walk(directory)) {
            for (var file : files.filter(Files::isRegularFile).toList()) {
                if (!file.getFileName().toString().equals(MessageStore.META_FILE)) {
                    result.put(directory.relativize(file).toString(), HexFormat.of().formatHex(Files.readAllBytes(file))
                            + ":" + Files.getLastModifiedTime(file));
                }
            }
        }
        return result;
    }

    private void assertMoved(String key, MessageMeta old, Map<String, String> bytes, String folderKey) throws Exception {
        assertThat(store().keys()).containsExactly(key);
        assertThat(refs(folderKey)).containsExactlyEntriesOf(Map.of("2", key));
        var meta = store().readMeta(key).orElseThrow();
        assertThat(meta.folder()).isEqualTo("B");
        assertThat(meta.fingerprint()).isEqualTo(IDENTITY);
        assertThat(meta.size()).isEqualTo(old.size()).isNotEqualTo(IDENTITY.size());
        assertThat(meta.sha256()).isEqualTo(old.sha256());
        assertThat(meta.downloadedAt()).isEqualTo(old.downloadedAt());
        assertThat(meta.state()).isEqualTo(old.state());
        assertThat(meta.error()).isEqualTo(old.error());
        assertThat(content(key)).isEqualTo(bytes);
        assertThat(source.downloadCalls).isZero();
        try (var reader = mail.mcp.index.MailIndexReader.open(connectionDir).orElseThrow()) {
            assertThat(reader.passage(key, null, 0, 1).text()).isEqualTo("Saved body");
            assertThat(reader.entry(key).card().subject()).isEqualTo("Saved subject");
            assertThat(reader.entry(key).folder()).isEqualTo("B");
        }
    }

    @Test void movesChunksWithoutReconversion() throws Exception {
        String key = seedMove(false);
        var directory = store().messageDir(key);
        Files.writeString(directory.resolve("message.eml"), "Subject: Changed\r\n\r\nOther");
        Files.delete(directory.resolve("attachments/1__one.txt"));
        moveRemote();
        try (var index = MailIndex.openWriter(connectionDir)) {
            assertThatThrownBy(() -> new SyncRunner(store(), index, source, processor(), point -> {
                if (point.equals("metadataReassigned")) { throw new IllegalStateException("interrupted"); }
            }).run(p -> { })).hasMessage("interrupted");
        }
        // Simulate a committed DocValues write followed by interruption before MESSAGE replacement.
        try (var fs = org.apache.lucene.store.FSDirectory.open(connectionDir.resolve("index"));
             var writer = new org.apache.lucene.index.IndexWriter(fs, new org.apache.lucene.index.IndexWriterConfig())) {
            writer.updateNumericDocValue(new org.apache.lucene.index.Term("owner", key), "chunkFolder", 2);
        }
        run();
        source.flags("b", "2", true, true);
        run();
        assertThat(source.downloadCalls).isZero();
        try (var reader = mail.mcp.index.MailIndexReader.open(connectionDir).orElseThrow()) {
            assertThat(reader.entry(key).card().read()).isTrue();
            assertThat(reader.entry(key).card().folderKey()).isEqualTo("f2");
            for (var field : List.of(mail.mcp.index.SearchField.BODY, mail.mcp.index.SearchField.ATTACHMENT_TEXT)) {
                assertThat(reader.search("saved", field, "f1", 0, 10).total()).isZero();
                assertThat(reader.search("saved", field, "f2", 0, 10).hits().getFirst().card().key()).isEqualTo(key);
            }
        }
    }

    @Test void indexesEachMessageBeforeContinuing() throws Exception {
        source.putFolder("a", "A", "7", "1", "2");
        source.failOnDownload(2);
        try (var index = MailIndex.openWriter(connectionDir)) {
            assertThatThrownBy(() -> new SyncRunner(store(), index, source, processor()).run(p -> { }))
                    .isInstanceOf(ImapException.class);
            assertThat(index.keys()).hasSize(1);
            assertThat(source.foldersCalls).isOne();
            assertThat(store().folders().getFirst().cursor()).isNull();
        }
        source.failOnDownload(0);
        source.resetCounts();
        run();
        assertThat(source.downloadCalls).isOne();
        assertThat(store().folders().getFirst().cursor()).isEqualTo("7");
        String key = refs("f1").get("1");
        Files.writeString(store().messageDir(key).resolve("meta.json"), "must not be read");
        source.resetCounts();
        run();
        assertThat(source.downloadCalls).isZero();
        assertThat(source.metadataCalls).isZero();
        try (var reader = mail.mcp.index.MailIndexReader.open(connectionDir).orElseThrow()) {
            assertThat(reader.passage(key, null, 0, 1).text()).contains("Message 1");
        }
    }

    @Test void moveReusesKeyAndContentInEitherFolderOrder() throws Exception {
        Path base = connectionDir;
        for (boolean reverse : List.of(false, true)) {
            connectionDir = base.resolve(String.valueOf(reverse));
            String key = seedMove(reverse);
            var old = store().readMeta(key).orElseThrow();
            var bytes = content(key);
            assertThat(bytes.keySet()).containsExactlyInAnyOrder("message.eml", Path.of("attachments", "1__one.txt").toString());
            moveRemote();
            assertThat(run()).allSatisfy(p -> {
                assertThat(p.downloaded()).isZero();
                assertThat(p.failed()).isZero();
                assertThat(p.removed()).isZero();
            });
            assertThat(refs(reverse ? "f2" : "f1")).isEmpty();
            assertMoved(key, old, bytes, reverse ? "f1" : "f2");
            run();
            assertMoved(key, old, bytes, reverse ? "f1" : "f2");
        }
    }

    @Test void moveFromVanishedFolderPreservesReassignedDirectory() throws Exception {
        String key = seedMove(false);
        var old = store().readMeta(key).orElseThrow();
        var bytes = content(key);
        moveRemote();
        source.removeFolder("a");
        assertThat(run()).containsExactly(new FolderProgress("A", 0, 0, 0, false, true),
                new FolderProgress("B", 0, 0, 0, false, true));
        assertThat(store().folders()).containsExactly(new LocalFolder("f2", "b", "B", "7"));
        assertMoved(key, old, bytes, "f2");
    }

    @Test void ambiguousOrIncompleteMoveIdentityFallsBackToDownload() throws Exception {
        var incomplete = java.util.Arrays.asList(
                null,
                new MessageFingerprint(null, IDENTITY.size(), IDENTITY.sentAt(), IDENTITY.from(), IDENTITY.subject()),
                new MessageFingerprint(" ", IDENTITY.size(), IDENTITY.sentAt(), IDENTITY.from(), IDENTITY.subject()),
                new MessageFingerprint("<one@example.com> <two@example.com>", IDENTITY.size(), IDENTITY.sentAt(), IDENTITY.from(), IDENTITY.subject()),
                new MessageFingerprint(IDENTITY.messageId(), null, IDENTITY.sentAt(), IDENTITY.from(), IDENTITY.subject()),
                new MessageFingerprint(IDENTITY.messageId(), 0L, IDENTITY.sentAt(), IDENTITY.from(), IDENTITY.subject()),
                new MessageFingerprint(IDENTITY.messageId(), IDENTITY.size(), null, IDENTITY.from(), IDENTITY.subject()),
                new MessageFingerprint(IDENTITY.messageId(), IDENTITY.size(), IDENTITY.sentAt(), " ", IDENTITY.subject()),
                new MessageFingerprint(IDENTITY.messageId(), IDENTITY.size(), IDENTITY.sentAt(), IDENTITY.from(), " "));
        Path base = connectionDir;
        int n = 0;
        for (var fingerprint : incomplete) {
            connectionDir = base.resolve("incomplete" + n++);
            String key = seedMove(false);
            moveRemote();
            source.fingerprint("b", "2", fingerprint);
            run();
            assertThat(source.downloadCalls).isEqualTo(1);
            assertThat(store().messageDir(key)).doesNotExist();
            assertThat(refs("f2").get("2")).isNotEqualTo(key);
        }
        for (boolean duplicateOld : List.of(false, true)) {
            connectionDir = base.resolve("duplicate" + duplicateOld);
            String key = seedMove(false);
            if (duplicateOld) {
                source.putFolder("a", "A", "7", "1", "3");
                source.fingerprint("a", "3", IDENTITY);
                run();
            }
            moveRemote();
            if (!duplicateOld) {
                source.putFolder("b", "B", "7", "2", "3");
                source.fingerprint("b", "3", IDENTITY);
            }
            source.resetCounts();
            run();
            assertThat(source.downloadCalls).isEqualTo(duplicateOld ? 1 : 2);
            assertThat(store().messageDir(key)).doesNotExist();
        }
    }

    @Test void retainedCopyAndChangedMetadataDoNotReuseKey() throws Exception {
        Path base = connectionDir;
        var changed = List.of(
                new MessageFingerprint("<Move@example.com>", IDENTITY.size(), IDENTITY.sentAt(), IDENTITY.from(), IDENTITY.subject()),
                new MessageFingerprint(IDENTITY.messageId(), IDENTITY.size() + 1, IDENTITY.sentAt(), IDENTITY.from(), IDENTITY.subject()),
                new MessageFingerprint(IDENTITY.messageId(), IDENTITY.size(), IDENTITY.sentAt().plusSeconds(1), IDENTITY.from(), IDENTITY.subject()),
                new MessageFingerprint(IDENTITY.messageId(), IDENTITY.size(), IDENTITY.sentAt(), "sender@example.com", IDENTITY.subject()),
                new MessageFingerprint(IDENTITY.messageId(), IDENTITY.size(), IDENTITY.sentAt(), IDENTITY.from(), "exact decoded subject"));
        int n = 0;
        for (var fingerprint : changed) {
            connectionDir = base.resolve("changed" + n++);
            String key = seedMove(false);
            moveRemote();
            source.fingerprint("b", "2", fingerprint);
            run();
            assertThat(source.downloadCalls).isEqualTo(1);
            assertThat(store().messageDir(key)).doesNotExist();
        }
        connectionDir = base.resolve("retained");
        String key = seedMove(false);
        source.putFolder("c", "C", "7", "3");
        source.fingerprint("c", "3", IDENTITY);
        run();
        // Known fingerprints are never fetched again: the stored one keeps the copy ambiguous.
        source.fingerprint("c", "3", null);
        moveRemote();
        source.resetCounts();
        run();
        assertThat(source.downloadCalls).isEqualTo(1);
        assertThat(store().messageDir(key)).doesNotExist();
        assertThat(store().readMeta(refs("f3").get("3")).orElseThrow().fingerprint()).isEqualTo(IDENTITY);
        source.removeFolder("c");
    }

    @Test void duplicateMessageIdsWithDifferentMetadataStillAllowUniqueMove() throws Exception {
        String key = seedMove(false);
        source.putFolder("c", "C", "7", "3");
        var different = new MessageFingerprint(IDENTITY.messageId(), IDENTITY.size(), IDENTITY.sentAt(),
                IDENTITY.from(), "Different subject");
        source.fingerprint("c", "3", different);
        run();
        String retained = refs("f3").get("3");
        var bytes = content(key);
        moveRemote();
        source.resetCounts();
        run();
        assertThat(source.downloadCalls).isZero();
        assertThat(refs("f2")).containsEntry("2", key);
        assertThat(refs("f3")).containsEntry("3", retained);
        assertThat(store().keys()).containsExactlyInAnyOrder(key, retained);
        assertThat(content(key)).isEqualTo(bytes);
    }

    @Test void retainedCopyWithoutStoredFingerprintIsNotFetchedAndDoesNotBlockReuse() throws Exception {
        String key = seedMove(false);
        source.putFolder("c", "C", "7", "3");
        run(); // This retained copy has no saved fingerprint.
        source.fingerprint("c", "3", IDENTITY);
        moveRemote();
        source.resetCounts();
        run();
        assertThat(source.downloadCalls).isZero();
        assertThat(source.metadataCalls).as("only the added ref").isEqualTo(1);
        assertThat(refs("f2")).containsEntry("2", key);
        assertThat(store().readMeta(refs("f3").get("3")).orElseThrow().fingerprint()).isNull();
    }

    @Test void interruptionDuringOtherDownloadsKeepsTheCommittedMove() throws Exception {
        String key = seedMove(false);
        var old = store().readMeta(key).orElseThrow();
        var bytes = content(key);
        moveRemote();
        source.putFolder("b", "B", "7", "2", "3");
        source.failOnDownload(1);
        assertThatThrownBy(this::run).isInstanceOf(ImapException.class);
        assertThat(refs("f2")).containsEntry("2", key);
        assertThat(store().folders()).allSatisfy(f -> assertThat(f.cursor()).isEqualTo("7"));
        source.failOnDownload(0);
        source.resetCounts();
        run();
        assertThat(source.downloadCalls).isEqualTo(1); // Only the unrelated addition.
        assertThat(refs("f2")).containsEntry("2", key).containsKey("3");
        assertThat(content(key)).isEqualTo(bytes);
        assertThat(store().readMeta(key).orElseThrow().downloadedAt()).isEqualTo(old.downloadedAt());
    }

    @Test void messageWithoutStoredFingerprintIsNotFetchedAndMovesByItsSavedHeaders() throws Exception {
        byte[] mime = ("Message-ID: <legacy@example.com>\r\nDate: Sun, 25 Oct 2026 12:00:00 +0000\r\n"
                + "From: Legacy Sender <legacy@example.com>\r\nSubject: =?UTF-8?B?0KHRgtCw0YDQvtC1?=\r\n"
                + "MIME-Version: 1.0\r\nContent-Type: text/plain\r\n\r\nSaved before move detection\r\n")
                .getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        var local = new MessageFingerprint("<legacy@example.com>", (long) mime.length,
                Instant.parse("2026-10-25T12:00:00Z"), "legacy@example.com", "Старое");
        Path base = connectionDir;
        for (boolean sameSize : List.of(true, false)) {
            connectionDir = base.resolve("sameSize" + sameSize);
            source = new FakeMailSource();
            source.putFolder("a", "A", "7", "1");
            source.putFolder("b", "B", "7");
            source.putMime("a", "1", mime);
            run(); // no fingerprint from the server: like mail saved before move detection
            String key = refs("f1").get("1");
            assertThat(store().readMeta(key).orElseThrow().fingerprint()).isNull();
            source.resetCounts();
            run();
            assertThat(source.metadataCalls).as("known refs are not fetched again").isZero();
            assertThat(store().readMeta(key).orElseThrow().fingerprint()).isNull();

            source.putFolder("a", "A", "7");
            source.putFolder("b", "B", "7", "2");
            source.putMime("b", "2", mime);
            // EWS reports item:Size, not the MIME length: such a mismatch must only prevent reuse.
            source.fingerprint("b", "2", sameSize ? local : new MessageFingerprint(local.messageId(),
                    local.size() + 100, local.sentAt(), local.from(), local.subject()));
            source.resetCounts();
            run();
            if (sameSize) {
                assertThat(source.downloadCalls).isZero();
                assertThat(refs("f2")).containsEntry("2", key);
                assertThat(store().readMeta(key).orElseThrow().fingerprint()).isEqualTo(local);
            } else {
                assertThat(source.downloadCalls).isEqualTo(1);
                assertThat(store().messageDir(key)).doesNotExist();
            }
        }
    }

    @Test void uidValidityResetNeverUsesMoveHeuristic() throws Exception {
        Path base = connectionDir;
        for (boolean sourceReset : List.of(false, true)) {
            connectionDir = base.resolve("reset" + sourceReset);
            String key = seedMove(false);
            moveRemote();
            if (sourceReset) { source.putFolder("a", "A", "8"); }
            else { source.putFolder("b", "B", "8", "2"); }
            assertThat(run()).filteredOn(FolderProgress::reset).hasSize(1);
            assertThat(source.downloadCalls).isEqualTo(1);
            assertThat(store().messageDir(key)).doesNotExist();
        }
    }

    @Test void moveDiscoveryFailureDoesNotDeleteCandidatesOrAdvanceCursors() throws Exception {
        Path base = connectionDir;
        for (boolean vanish : List.of(false, true)) {
            connectionDir = base.resolve("discovery" + vanish);
            String key = seedMove(false);
            var old = store().readMeta(key).orElseThrow();
            var bytes = content(key);
            var folders = store().folders();
            moveRemote();
            if (vanish) { source.removeFolder("a"); }
            source.failMetadataAt = 1; // only folder B has an added ref
            assertThatThrownBy(this::run).isInstanceOf(ImapException.class);
            assertThat(store().readMeta(key)).contains(old);
            assertThat(content(key)).isEqualTo(bytes);
            assertThat(store().folders()).isEqualTo(folders);
            assertThat(refs("f1")).containsEntry("1", key);
            assertThat(source.downloadCalls).isZero();
            source.failMetadataAt = 0;
            run();
            assertMoved(key, old, bytes, "f2");
        }
    }

    @Test void interruptedMoveConvergesWithoutContentLossOrRepeatDownload() throws Exception {
        Path base = connectionDir;
        for (String point : List.of("metadataReassigned", "movesCommitted", "beforeCursorSave")) {
            connectionDir = base.resolve(point);
            String key = seedMove(false);
            var old = store().readMeta(key).orElseThrow();
            var bytes = content(key);
            moveRemote();
            source.removeFolder("a");
            source.removeFolder("b");
            source.putFolder("new", "B", "new-cursor", "2");
            source.fingerprint("new", "2", IDENTITY);
            try (var index = MailIndex.openWriter(connectionDir)) {
                assertThatThrownBy(() -> new SyncRunner(store(), index, source, processor(), p -> {
                    if (p.equals(point)) { throw new IllegalStateException("Synthetic interruption"); }
                }).run(p -> { })).hasMessage("Synthetic interruption");
            }
            assertThat(store().folders()).containsExactly(new LocalFolder("f3", "new", "B", null),
                    new LocalFolder("f1", "a", "A", "7"), new LocalFolder("f2", "b", "B", "7"));
            assertThat(store().readMeta(key).orElseThrow().folderKey()).isEqualTo("f3");
            try (var index = MailIndex.openWriter(connectionDir)) {
                assertThat(index.folderRefs("f1").containsKey("1")).isEqualTo(point.equals("metadataReassigned"));
                SyncRunner.restore(store(), index, processor());
                assertThat(index.folderRefs("f1")).isEmpty();
                assertThat(index.folderRefs("f3")).containsEntry("2", key);
            }
            run();
            assertMoved(key, old, bytes, "f3");
            run();
            assertMoved(key, old, bytes, "f3");
            assertThat(store().folders()).containsExactly(new LocalFolder("f3", "new", "B", "new-cursor"));
            source.removeFolder("new");
        }
    }

    @Test void failedDownloadedUnseededAndOtherConnectionEntriesCannotSupplyMoves() throws Exception {
        Path base = connectionDir;
        for (String kind : List.of("failed", "downloaded", "unseeded", "missingMime", "otherConnection")) {
            connectionDir = base.resolve(kind);
            String key = seedMove(false);
            var old = store().readMeta(key).orElseThrow();
            if (kind.equals("otherConnection")) {
                connectionDir = base.resolve("other-destination");
            } else {
                var meta = new MessageMeta(key, old.folderKey(), old.folder(), old.ref(), old.size(), old.sha256(), old.downloadedAt(),
                        kind.equals("failed") ? MessageState.FAILED : kind.equals("downloaded") ? MessageState.DOWNLOADED : old.state(),
                        null, kind.equals("unseeded") ? null : old.fingerprint());
                store().writeMeta(meta);
                if (kind.equals("missingMime")) { Files.delete(store().messageDir(key).resolve(MessageStore.MESSAGE_FILE)); }
                try (var index = MailIndex.openWriter(connectionDir)) { index.put(meta, null, java.util.List.of()); }
            }
            moveRemote();
            source.resetCounts();
            run();
            assertThat(source.downloadCalls).isEqualTo(1);
            assertThat(store().keys()).doesNotContain(key);
        }
    }

    @Test void statusIsRunningDuringTheRunAndCompletedAfter() {
        source.putFolder("inbox", "INBOX", "7", messageRefs(101));
        List<FolderProgress> seen = new ArrayList<>();
        try (var index = MailIndex.openWriter(connectionDir)) {
            new SyncRunner(store(), index, source, processor()).run(p -> {
                seen.add(p);
                var status = store().readSyncStatus().orElseThrow();
                assertThat(status.state()).isEqualTo("running");
                assertThat(status.pid()).isEqualTo(ProcessHandle.current().pid());
                assertThat(status.finishedAt()).isNull();
                assertThat(status.folders()).containsExactly(p);
            });
        }
        assertThat(seen).hasSize(2);
        var status = store().readSyncStatus().orElseThrow();
        assertThat(status.state()).isEqualTo("completed");
        assertThat(status.finishedAt()).isAfterOrEqualTo(status.startedAt());
        assertThat(status.folders()).containsExactly(seen.getLast());
        assertThat(status.signInRejected()).isFalse();
    }

    @Test void failureWritesFailedStatusAndRethrows() {
        source.putFolder("inbox", "INBOX", "7", "1");
        source.failOnDownload(1);
        try (var index = MailIndex.openWriter(connectionDir)) {
            assertThatThrownBy(() -> new SyncRunner(store(), index, source, processor()).run(p -> { }))
                    .isInstanceOf(ImapException.class);
        }
        var status = store().readSyncStatus().orElseThrow();
        assertThat(status.state()).isEqualTo("failed");
        assertThat(status.finishedAt()).isAfterOrEqualTo(status.startedAt());
        assertThat(status.error()).isEqualTo(SyncErrors.describe(new ImapException(ImapException.Kind.CONNECTION)));
        assertThat(status.signInRejected()).isFalse();
    }

    @Test void phasesAreRecordedBeforeTheListenerHearsOfThem() {
        source.putFolder("inbox", "INBOX", "7", "2", "1");
        source.putFolder("archive", "Archive", "9");
        run();
        source.putFolder("inbox", "INBOX", "7", "3", "1");
        // A failed last run makes the next run compare every meta.json with the index.
        store().writeSyncStatus(new SyncStatus("failed", 1, Instant.now(), Instant.now(), List.of(), "x", false, "downloading"));
        List<String> events = new ArrayList<>();
        try (var index = MailIndex.openWriter(connectionDir)) {
            new SyncRunner(store(), index, source, processor()).run(new SyncListener() {
                private String phase() { return store().readSyncStatus().orElseThrow().phase(); }
                @Override public void checkingLocal(boolean full) { events.add(phase() + " full=" + full); }
                @Override public void checked(int count) { events.add("checked " + count); }
                @Override public void signingIn() {
                    assertThat(source.foldersCalls).as("before the mailbox is read").isEqualTo(1);
                    events.add(phase());
                }
                @Override public void checkingFolders(int folders) { events.add(phase() + " " + folders); }
                @Override public void changes(String path, int added, int removed) { events.add(path + " +" + added + " -" + removed); }
                @Override public void applyingChanges() { events.add(phase()); }
                @Override public void progress(FolderProgress progress) { events.add(phase() + " " + progress.path()); }
            });
        }
        assertThat(events).containsExactly("checkingLocal full=true", "checked 1", "checked 2", "signingIn",
                "checkingFolders 2", "INBOX +1 -1", "applyingChanges", "downloading INBOX", "downloading Archive");
        var status = store().readSyncStatus().orElseThrow();
        assertThat(status.state()).isEqualTo("completed");
        assertThat(status.phase()).isEqualTo("downloading");
    }

    @Test void preparingModelPhaseRunsBeforeCheckingLocalAndSignIn() throws Exception {
        Path modelData = connectionDir.resolve("model-data-phase");
        TestEmbeddings.install(modelData, TestEmbeddings.MODEL_ID, "test-v1", 4096, 1, 4);
        var backend = new TestEmbeddings.FakeBackend();
        backend.dimension = 4;
        source.putFolder("inbox", "INBOX", "7");
        List<String> events = new ArrayList<>();
        try (var embeddings = TestEmbeddings.create(TestEmbeddings.properties(modelData, TestEmbeddings.MODEL_ID),
                (dir, spec, device, nativeCache) -> backend);
             var index = MailIndex.openWriter(connectionDir, false, "test-v1")) {
            new SyncRunner(store(), index, source, processor(), embeddings).run(new SyncListener() {
                private String phase() { return store().readSyncStatus().orElseThrow().phase(); }
                @Override public void preparingModel() {
                    assertThat(source.foldersCalls).isZero();
                    events.add(phase());
                }
                @Override public void checkingLocal(boolean full) { events.add(phase()); }
                @Override public void signingIn() { events.add(phase()); }
            });
        }
        assertThat(events).containsExactly("preparingModel", "checkingLocal", "signingIn");
    }

    @Test void phaseProgressTracksLocalRebuildAndDownloadsAndClearsOnCompletion() {
        source.putFolder("inbox", "INBOX", "7", "1", "2", "3");
        run();
        // Rebuild from saved originals (as on a schema upgrade) while also downloading 2 new messages.
        source.putFolder("inbox", "INBOX", "8", "1", "2", "3", "4", "5");
        source.putFolder("archive", "Archive", "9");
        List<mail.mcp.model.PhaseProgress> rebuildProgress = new ArrayList<>();
        List<mail.mcp.model.PhaseProgress> folderCheckProgress = new ArrayList<>();
        try (var index = MailIndex.openWriter(connectionDir, true)) {
            new SyncRunner(store(), index, source, processor()).run(new SyncListener() {
                @Override public void restored(int count) {
                    var status = store().readSyncStatus().orElseThrow();
                    assertThat(status.phase()).isEqualTo("checkingLocal");
                    rebuildProgress.add(status.progress());
                }
                @Override public void changes(String path, int added, int removed) {
                    var status = store().readSyncStatus().orElseThrow();
                    assertThat(status.phase()).isEqualTo("checkingFolders");
                    folderCheckProgress.add(status.progress());
                }
            });
        }
        assertThat(rebuildProgress).isNotEmpty();
        assertThat(rebuildProgress.getFirst()).isEqualTo(new mail.mcp.model.PhaseProgress(0, 3, "messages"));
        assertThat(rebuildProgress.getLast()).isEqualTo(new mail.mcp.model.PhaseProgress(3, 3, "messages"));
        assertThat(folderCheckProgress).contains(new mail.mcp.model.PhaseProgress(0, 2, "folders"));
        var done = store().readSyncStatus().orElseThrow();
        assertThat(done.state()).isEqualTo("completed");
        assertThat(done.progress()).isNull();
    }

    @Test void failedDownloadRetainsPhaseProgress() {
        source.putFolder("inbox", "INBOX", "7", "1", "2");
        source.failOnDownload(2);
        try (var index = MailIndex.openWriter(connectionDir)) {
            assertThatThrownBy(() -> new SyncRunner(store(), index, source, processor()).run(p -> { }))
                    .isInstanceOf(ImapException.class);
        }
        var status = store().readSyncStatus().orElseThrow();
        assertThat(status.state()).isEqualTo("failed");
        assertThat(status.phase()).isEqualTo("downloading");
        assertThat(status.progress()).isEqualTo(new mail.mcp.model.PhaseProgress(0, 2, "messages"));
    }

    @Test void folderGoneDuringDownloadsIsSkippedAndTheNextRunRemovesItsMessages() {
        source.putFolder("inbox", "INBOX", "7", "1", "2", "3");
        source.putFolder("archive", "Archive", "9", "4");
        source.folderGoneOnDownload(2);
        assertThat(run()).containsExactly(new FolderProgress("INBOX", 1, 0, 0, false, true, false, true),
                new FolderProgress("Archive", 1, 0, 0, false, true));
        assertThat(store().readSyncStatus().orElseThrow().state()).isEqualTo("completed");
        assertThat(store().keys()).as("no directory left for the message that was not downloaded").hasSize(2);
        assertThat(store().folders()).extracting(LocalFolder::path, LocalFolder::cursor)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("INBOX", null), org.assertj.core.groups.Tuple.tuple("Archive", "9"));

        source.resetCounts();
        assertThat(run()).containsExactly(new FolderProgress("INBOX", 0, 0, 1, false, true),
                new FolderProgress("Archive", 0, 0, 0, false, true));
        assertThat(store().keys()).hasSize(1);
        assertThat(source.downloadCalls).isZero();
    }

    @Test void folderGoneAfterListingIsSkippedWithItsOldCursor() {
        source.putFolder("inbox", "INBOX", "7", "1");
        source.putFolder("archive", "Archive", "9", "2");
        run();
        source.putFolder("archive", "Archive", "9", "2", "3");
        source.goneAfterListing.add("archive");
        source.resetCounts();
        assertThat(run()).containsExactly(new FolderProgress("Archive", 0, 0, 0, false, true, false, true),
                new FolderProgress("INBOX", 0, 0, 0, false, true));
        assertThat(source.downloadCalls).isZero();
        assertThat(store().folders()).extracting(LocalFolder::path, LocalFolder::cursor)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("INBOX", "7"), org.assertj.core.groups.Tuple.tuple("Archive", "9"));

        assertThat(run()).containsExactly(new FolderProgress("Archive", 0, 0, 1, false, true),
                new FolderProgress("INBOX", 0, 0, 0, false, true));
        assertThat(store().folders()).extracting(LocalFolder::path).containsExactly("INBOX");
    }

    @Test void failedRunKeepsThePhaseWhereItStopped() {
        source.putFolder("inbox", "INBOX", "7", "1");
        source.failOnDownload(1);
        try (var index = MailIndex.openWriter(connectionDir)) {
            assertThatThrownBy(() -> new SyncRunner(store(), index, source, processor()).run(p -> { }))
                    .isInstanceOf(ImapException.class);
        }
        assertThat(store().readSyncStatus().orElseThrow().phase()).isEqualTo("downloading");
    }

    @Test void rebuiltIndexReportsRestoredMessagesBeforeTheMailboxIsRead() {
        source.putFolder("inbox", "INBOX", "7", "2", "1");
        source.putFolder("archive", "Archive", "9", "3");
        run();
        List<Integer> restored = new ArrayList<>();
        int foldersCalls = source.foldersCalls;
        try (var index = MailIndex.openWriter(connectionDir, true)) {
            new SyncRunner(store(), index, source, processor()).run(p -> { }, count -> {
                assertThat(source.foldersCalls).as("restored before the mailbox is read").isEqualTo(foldersCalls);
                restored.add(count);
            });
        }
        assertThat(restored).containsExactly(1, 2, 3);
        assertThat(source.downloadCalls).isEqualTo(3);
    }

    @Test void firstRunDownloadsEverythingAndSecondRunNothing() throws Exception {
        source.putFolder("inbox", "INBOX", "7", "2", "1");
        source.putFolder("archive", "Archive", "9", "3");
        Instant before = Instant.now();
        assertThat(run()).containsExactly(new FolderProgress("INBOX", 2, 0, 0, false, true),
                new FolderProgress("Archive", 1, 0, 0, false, true));
        Instant after = Instant.now();
        assertThat(source.downloadCalls).isEqualTo(3);
        assertThat(source.foldersCalls).isEqualTo(1);
        assertThat(source.changesCalls).isEqualTo(2);
        assertThat(store().folders()).containsExactly(new LocalFolder("f1", "inbox", "INBOX", "7"),
                new LocalFolder("f2", "archive", "Archive", "9"));
        assertThat(refs("f1")).containsOnlyKeys("1", "2");
        assertThat(refs("f2")).containsOnlyKeys("3");
        for (var folder : store().folders()) {
            for (var entry : refs(folder.key()).entrySet()) {
                var meta = store().readMeta(entry.getValue()).orElseThrow();
                byte[] bytes = FakeMailSource.mime(entry.getKey());
                assertThat(Files.readAllBytes(store().messageDir(meta.key()).resolve(MessageStore.MESSAGE_FILE)))
                        .isEqualTo(bytes);
                assertThat(meta.key()).isEqualTo(entry.getValue());
                assertThat(meta.folderKey()).isEqualTo(folder.key());
                assertThat(meta.folder()).isEqualTo(folder.path());
                assertThat(meta.ref()).isEqualTo(entry.getKey());
                assertThat(meta.size()).isEqualTo(bytes.length);
                assertThat(meta.sha256()).isEqualTo(HexFormat.of().formatHex(
                        MessageDigest.getInstance("SHA-256").digest(bytes)));
                assertThat(meta.downloadedAt()).isBetween(before, after);
                assertThat(meta.state()).isEqualTo(MessageState.CONVERTED);
                assertThat(meta.error()).isNull();
            }
        }
        var keys = store().keys();
        source.resetCounts();
        assertThat(run()).allSatisfy(p -> assertThat(p.downloaded()).isZero());
        assertThat(source.downloadCalls).isZero();
        assertThat(store().keys()).isEqualTo(keys);
    }

    @Test void newMessageIsDownloadedAlone() {
        source.putFolder("inbox", "INBOX", "7", "1");
        run();
        String oldKey = refs("f1").get("1");
        source.putFolder("inbox", "INBOX", "7", "1", "2");
        source.resetCounts();
        assertThat(run()).containsExactly(new FolderProgress("INBOX", 1, 0, 0, false, true));
        assertThat(source.downloadCalls).isEqualTo(1);
        assertThat(refs("f1")).containsOnlyKeys("1", "2").containsEntry("1", oldKey);
    }

    /** The first {@code failures} downloads fail as a briefly locked local file would. */
    private MailSource flakyDownloads(int failures) {
        var calls = new AtomicInteger();
        return new MailSource() {
            @Override public List<RemoteFolder> folders() { return source.folders(); }
            @Override public FolderChanges changes(RemoteFolder folder, String cursor, Set<String> known) {
                return source.changes(folder, cursor, known);
            }
            @Override public Map<String, mail.mcp.source.RemoteMessageInfo> metadata(
                    RemoteFolder folder, String cursor, java.util.Collection<String> refs) {
                return source.metadata(folder, cursor, refs);
            }
            @Override public Downloaded download(RemoteFolder folder, String ref, Path target) {
                if (calls.incrementAndGet() <= failures) {
                    throw new UncheckedIOException(new IOException("synthetic local storage failure"));
                }
                return source.download(folder, ref, target);
            }
            @Override public void close() { }
        };
    }

    @Test void transientLocalStorageErrorIsRetriedForOneMessage() {
        source.putFolder("inbox", "INBOX", "7", "1");
        List<FolderProgress> progress = new ArrayList<>();
        try (var index = MailIndex.openWriter(connectionDir)) {
            new SyncRunner(store(), index, flakyDownloads(1), processor()).run(progress::add);
        }
        assertThat(progress).containsExactly(new FolderProgress("INBOX", 1, 0, 0, false, true));
        String key = refs("f1").get("1");
        assertThat(store().readMeta(key).orElseThrow().state()).isEqualTo(MessageState.CONVERTED);
    }

    @Test void persistentLocalStorageErrorStillFailsTheRun() {
        source.putFolder("inbox", "INBOX", "7", "1");
        try (var index = MailIndex.openWriter(connectionDir)) {
            assertThatThrownBy(() -> new SyncRunner(store(), index, flakyDownloads(Integer.MAX_VALUE), processor())
                    .run(p -> { })).isInstanceOf(UncheckedIOException.class);
        }
        assertThat(store().readSyncStatus().orElseThrow().state()).isEqualTo("failed");
        assertThat(refs("f1")).isEmpty();
    }

    @Test void statusWriteFailureDoesNotStopTheRun() {
        var mapper = new JsonConfig().mailMcpObjectMapper().rebuild()
                .addModule(new SimpleModule("synthetic status failure").addSerializer(SyncStatus.class,
                        new ValueSerializer<SyncStatus>() {
                            @Override public void serialize(SyncStatus value, JsonGenerator generator,
                                                            SerializationContext context) {
                                throw new IllegalStateException("synthetic status write failure");
                            }
                        }))
                .build();
        var store = new MessageStore(connectionDir, mapper);
        source.putFolder("inbox", "INBOX", "7", "1");
        List<FolderProgress> progress = new ArrayList<>();
        try (var index = MailIndex.openWriter(connectionDir)) {
            new SyncRunner(store, index, source, new MessageProcessor(store, new mail.mcp.convert.Pandoc("pandoc"), TestSettings.INDEXING))
                    .run(progress::add);
        }
        assertThat(progress).containsExactly(new FolderProgress("INBOX", 1, 0, 0, false, true));
        assertThat(refs("f1")).containsOnlyKeys("1");
        assertThat(connectionDir.resolve(MessageStore.SYNC_STATUS_FILE)).doesNotExist();
    }

    @Test void removedMessageLosesDirectoryAndDocument() {
        source.putFolder("inbox", "INBOX", "7", "1", "2");
        run();
        String oldKey = refs("f1").get("1");
        source.putFolder("inbox", "INBOX", "7", "2");
        source.resetCounts();
        assertThat(run()).containsExactly(new FolderProgress("INBOX", 0, 0, 1, false, true));
        assertThat(store().messageDir(oldKey)).doesNotExist();
        assertThat(refs("f1")).containsOnlyKeys("2");
        assertThat(source.downloadCalls).isZero();
    }

    @Test void changedCursorResetsTheFolder() {
        source.putFolder("inbox", "INBOX", "7", "1", "2");
        run();
        var oldKeys = store().keys();
        source.putFolder("inbox", "INBOX", "8", "2", "3");
        source.resetCounts();
        // A reset must remove all local refs even when a source omits its removed list.
        MailSource resetSource = new MailSource() {
            @Override public Map<String, mail.mcp.source.RemoteMessageInfo> metadata(RemoteFolder f, String c, java.util.Collection<String> r) {
                return source.metadata(f, c, r);
            }
            @Override public List<RemoteFolder> folders() { return source.folders(); }
            @Override public FolderChanges changes(RemoteFolder folder, String cursor, Set<String> known) {
                var changes = source.changes(folder, cursor, known);
                assertThat(changes.reset()).isTrue();
                return new FolderChanges(changes.added(), List.of(), changes.cursor(), true);
            }
            @Override public Downloaded download(RemoteFolder folder, String ref, Path target) {
                return source.download(folder, ref, target);
            }
            @Override public void close() { }
        };
        List<FolderProgress> progress = new ArrayList<>();
        try (var index = MailIndex.openWriter(connectionDir)) {
            new SyncRunner(store(), index, resetSource, processor()).run(progress::add);
        }
        assertThat(progress).containsExactly(new FolderProgress("INBOX", 2, 0, 2, true, true));
        assertThat(source.downloadCalls).isEqualTo(2);
        oldKeys.forEach(key -> assertThat(store().messageDir(key)).doesNotExist());
        assertThat(store().keys()).doesNotContainAnyElementsOf(oldKeys);
        assertThat(refs("f1")).containsOnlyKeys("2", "3");
        assertThat(store().folders().getFirst().cursor()).isEqualTo("8");
    }

    @Test void vanishedFolderIsDeletedWithItsMessages() {
        source.putFolder("inbox", "INBOX", "7", "1", "2");
        source.putFolder("archive", "Archive", "9", "3");
        run();
        var vanishedKeys = refs("f1").values();
        source.removeFolder("inbox");
        assertThat(run()).containsExactly(new FolderProgress("INBOX", 0, 0, 2, false, true),
                new FolderProgress("Archive", 0, 0, 0, false, true));
        vanishedKeys.forEach(key -> assertThat(store().messageDir(key)).doesNotExist());
        assertThat(refs("f1")).isEmpty();
        assertThat(refs("f2")).containsOnlyKeys("3");
        assertThat(store().folders()).containsExactly(new LocalFolder("f2", "archive", "Archive", "9"));
    }

    @Test void newFolderGetsTheNextKey() {
        source.putFolder("inbox", "INBOX", "7", "1");
        source.putFolder("archive", "Archive", "9", "2");
        run();
        source.removeFolder("inbox");
        source.putFolder("new", "New", "10", "3");
        run();
        assertThat(store().folders()).containsExactly(new LocalFolder("f2", "archive", "Archive", "9"),
                new LocalFolder("f3", "new", "New", "10"));
        assertThat(refs("f3")).containsOnlyKeys("3");
    }

    @Test void unavailableMessageIsFailedAndNotRetried() {
        source.putFolder("inbox", "INBOX", "7", "1", "2");
        source.markTooLarge("inbox", "1");
        assertThat(run()).containsExactly(new FolderProgress("INBOX", 1, 1, 0, false, true));
        String key = refs("f1").get("1");
        var failed = store().readMeta(key).orElseThrow();
        assertThat(failed.state()).isEqualTo(MessageState.FAILED);
        assertThat(failed.size()).isZero();
        assertThat(failed.sha256()).isNull();
        assertThat(failed.error()).isEqualTo("Message exceeds the size limit");
        assertThat(store().messageDir(key).resolve(MessageStore.MESSAGE_FILE)).doesNotExist();
        assertThat(refs("f1")).containsOnlyKeys("1", "2");
        source.resetCounts();
        run();
        assertThat(source.downloadCalls).isZero();
        source.putFolder("inbox", "INBOX", "7", "2");
        assertThat(run()).containsExactly(new FolderProgress("INBOX", 0, 0, 1, false, true));
        assertThat(store().messageDir(key)).doesNotExist();
        assertThat(refs("f1")).containsOnlyKeys("2");
    }

    @Test void interruptedRunResumesWithoutRedownloading() {
        source.putFolder("inbox", "INBOX", "7", messageRefs(250));
        source.failOnDownload(150);
        List<FolderProgress> progress = new ArrayList<>();
        try (var index = MailIndex.openWriter(connectionDir)) {
            assertThatThrownBy(() -> new SyncRunner(store(), index, source, processor()).run(progress::add))
                    .isInstanceOf(ImapException.class)
                    .hasMessage(new ImapException(ImapException.Kind.CONNECTION).getMessage());
            assertThat(index.folderRefs("f1")).hasSize(149);
        }
        assertThat(progress).containsExactly(new FolderProgress("INBOX", 100, 0, 0, false, false));
        assertThat(source.downloadCalls).isEqualTo(150);
        assertThat(store().folders()).containsExactly(new LocalFolder("f1", "inbox", "INBOX", null));
        assertThat(store().keys()).hasSize(150);
        assertThat(refs("f1")).hasSize(149);
        var incomplete = store().keys().stream().filter(key -> !store().hasMeta(key)).toList();
        assertThat(incomplete).hasSize(1);
        assertThat(store().keys().stream().filter(store()::hasMeta)).hasSize(149);
        source.failOnDownload(0);
        source.resetCounts();
        run();
        assertThat(source.downloadCalls).isEqualTo(101);
        assertThat(store().messageDir(incomplete.getFirst())).doesNotExist();
        assertThat(store().keys()).hasSize(250).allSatisfy(key -> assertThat(store().hasMeta(key)).isTrue());
        assertThat(refs("f1")).hasSize(250);
        assertThat(store().folders().getFirst().cursor()).isEqualTo("7");
    }

    @Test void deletedIndexIsRebuiltBeforeAnyDownload() throws Exception {
        source.putFolder("inbox", "INBOX", "7", "1", "2");
        run();
        var originalRefs = refs("f1");
        Path indexDir = connectionDir.resolve("index").toAbsolutePath().normalize();
        assertThat(indexDir.getParent()).isEqualTo(connectionDir.toAbsolutePath().normalize());
        try (var paths = Files.walk(indexDir)) {
            for (var path : paths.sorted(Comparator.reverseOrder()).toList()) { Files.delete(path); }
        }
        source.resetCounts();
        run();
        assertThat(source.downloadCalls).isZero();
        assertThat(refs("f1")).isEqualTo(originalRefs);
    }

    @Test void progressReportsBatchesAndFolderEnds() {
        source.putFolder("inbox", "INBOX", "7", messageRefs(250));
        assertThat(run()).containsExactly(new FolderProgress("INBOX", 100, 0, 0, false, false),
                new FolderProgress("INBOX", 200, 0, 0, false, false),
                new FolderProgress("INBOX", 250, 0, 0, false, true));
    }

    @Test void pathChangeKeepsKeyAndCursor() {
        source.putFolder("id", "Old", "7", "1");
        run();
        var originalRefs = refs("f1");
        source.putFolder("id", "New", "7", "1");
        source.resetCounts();
        assertThat(run()).containsExactly(new FolderProgress("New", 0, 0, 0, false, true));
        assertThat(store().folders()).containsExactly(new LocalFolder("f1", "id", "New", "7"));
        assertThat(refs("f1")).isEqualTo(originalRefs);
        assertThat(source.downloadCalls).isZero();
    }

    @Test void downloadedMessageWithoutIndexEntryIsProcessedOnReconcile() throws Exception {
        var store = store();
        store.saveFolders(List.of(new LocalFolder("f1", "inbox", "INBOX", "7")));
        String key = store.newKey();
        var dir = store.createMessageDir(key);
        Files.write(dir.resolve(MessageStore.MESSAGE_FILE), FakeMailSource.mime("1"));
        var meta = new mail.mcp.model.MessageMeta(key, "f1", "INBOX", "1", 12, "a".repeat(64),
                Instant.now(), MessageState.DOWNLOADED, null);
        store.writeMeta(meta);
        source.putFolder("inbox", "INBOX", "7", "1");
        run();
        assertThat(source.downloadCalls).isZero();
        assertThat(store.readMeta(key).orElseThrow().state()).isEqualTo(MessageState.CONVERTED);
        try (var reader = mail.mcp.index.MailIndexReader.open(connectionDir).orElseThrow()) {
            assertThat(reader.passage(key, null, 0, 1).text()).isEqualTo("Message 1\r\n");
        }
        assertThat(refs("f1")).containsEntry("1", key);
    }

    @Test void indexRebuildRestoresHeaderFields() throws Exception {
        source.putFolder("inbox", "INBOX", "7", "1");
        run();
        String key = refs("f1").get("1");
        Path body = store().messageDir(key).resolve("body.md");
        Files.writeString(body, "Saved Markdown rather than reparsed text");
        Path indexDir = connectionDir.resolve("index").toAbsolutePath().normalize();
        assertThat(indexDir.getParent()).isEqualTo(connectionDir.toAbsolutePath().normalize());
        try (var paths = Files.walk(indexDir)) {
            for (var path : paths.sorted(Comparator.reverseOrder()).toList()) { Files.delete(path); }
        }
        source.resetCounts();
        run();
        assertThat(source.downloadCalls).isZero();
        try (var directory = org.apache.lucene.store.FSDirectory.open(indexDir);
             var reader = org.apache.lucene.index.DirectoryReader.open(directory)) {
            var document = reader.storedFields().document(0);
            assertThat(document.get("subject")).isEqualTo("Synthetic message");
            assertThat(reader.storedFields().document(1).get("body")).isEqualTo("Message 1\r\n");
            assertThat(document.get("state")).isEqualTo("converted");
        }
    }
    @Test void ewsRescanPreservesKnownFilesAndReportsRescanned() throws Exception {
        source.putFolder("inbox", "INBOX", "7", "1");
        run();
        String key = refs("f1").get("1");
        byte[] before = Files.readAllBytes(store().messageDir(key).resolve(MessageStore.MESSAGE_FILE));
        source.putFolder("inbox", "INBOX", "7", messageRefs(102));
        source.resetCounts();
        MailSource rescan = new MailSource() {
            @Override public Map<String, mail.mcp.source.RemoteMessageInfo> metadata(RemoteFolder f, String c, java.util.Collection<String> r) {
                return source.metadata(f, c, r);
            }
            @Override public List<RemoteFolder> folders() { return source.folders(); }
            @Override public FolderChanges changes(RemoteFolder f, String c, Set<String> known) {
                var result = source.changes(f, c, known);
                return new FolderChanges(result.added(), result.removed(), result.cursor(), false, true);
            }
            @Override public Downloaded download(RemoteFolder f, String r, Path t) { return source.download(f, r, t); }
            @Override public void close() { }
        };
        List<FolderProgress> progress = new ArrayList<>();
        try (var index = MailIndex.openWriter(connectionDir)) {
            new SyncRunner(store(), index, rescan, processor()).run(progress::add);
        }
        assertThat(progress).hasSize(2).allSatisfy(p -> {
            assertThat(p.rescanned()).isTrue();
            assertThat(p.reset()).isFalse();
        });
        assertThat(store().readSyncStatus().orElseThrow().folders().getFirst().rescanned()).isTrue();
        assertThat(refs("f1")).containsEntry("1", key);
        assertThat(Files.readAllBytes(store().messageDir(key).resolve(MessageStore.MESSAGE_FILE))).isEqualTo(before);
        assertThat(source.downloadCalls).isEqualTo(101);
    }

    @Test void uidValidityResetStillReplacesKnownMessages() {
        source.putFolder("inbox", "INBOX", "7", "1");
        run();
        String old = refs("f1").get("1");
        source.putFolder("inbox", "INBOX", "8", "1");
        var progress = run().getFirst();
        assertThat(progress.reset()).isTrue();
        assertThat(progress.rescanned()).isFalse();
        assertThat(store().messageDir(old)).doesNotExist();
        assertThat(refs("f1").get("1")).isNotEqualTo(old);
    }


    @Test void flagOnlySyncUpdatesExistingMessageWithoutDownloadOrConversion() throws Exception {
        String key = seedMove(false);
        var old = store().readMeta(key).orElseThrow();
        var before = content(key);
        source.flags("a", "1", true, false);
        assertThat(run()).allSatisfy(p -> {
            assertThat(p.downloaded()).isZero(); assertThat(p.failed()).isZero(); assertThat(p.removed()).isZero();
        });
        var updated = store().readMeta(key).orElseThrow();
        assertThat(updated.read()).isTrue();
        assertThat(updated.flagged()).isFalse();
        assertThat(updated.sha256()).isEqualTo(old.sha256());
        assertThat(updated.downloadedAt()).isEqualTo(old.downloadedAt());
        assertThat(updated.state()).isEqualTo(old.state());
        assertThat(updated.error()).isEqualTo(old.error());
        assertThat(content(key)).isEqualTo(before);
        assertThat(source.downloadCalls).isZero();
        assertThat(source.metadataCalls).as("flags come with the changes").isZero();
        try (var reader = mail.mcp.index.MailIndexReader.open(connectionDir).orElseThrow()) {
            assertThat(reader.cards("f1", 0, 10).getFirst().read()).isTrue();
            assertThat(reader.cards("f1", 0, 10).getFirst().flagged()).isFalse();
        }
        var metaTime = Files.getLastModifiedTime(store().messageDir(key).resolve(MessageStore.META_FILE));
        int documentCount;
        try (var directory = org.apache.lucene.store.FSDirectory.open(connectionDir.resolve("index"));
             var reader = org.apache.lucene.index.DirectoryReader.open(directory)) {
            documentCount = reader.maxDoc();
        }
        run();
        assertThat(Files.getLastModifiedTime(store().messageDir(key).resolve(MessageStore.META_FILE))).isEqualTo(metaTime);
        try (var directory = org.apache.lucene.store.FSDirectory.open(connectionDir.resolve("index"));
             var reader = org.apache.lucene.index.DirectoryReader.open(directory)) {
            assertThat(reader.maxDoc()).isEqualTo(documentCount);
        }
        source.flags("a", "1", false, true);
        try (var index = MailIndex.openWriter(connectionDir)) {
            assertThatThrownBy(() -> new SyncRunner(store(), index, source, processor(), point -> {
                if (point.equals("metadataRefreshed")) { throw new IllegalStateException("synthetic stop"); }
            }).run(p -> { })).isInstanceOf(IllegalStateException.class);
        }
        assertThat(store().readMeta(key).orElseThrow().read()).isFalse();
        try (var reader = mail.mcp.index.MailIndexReader.open(connectionDir).orElseThrow()) {
            assertThat(reader.cards("f1", 0, 10).getFirst().read()).isTrue();
        }
        try (var index = MailIndex.openWriter(connectionDir)) {
            SyncRunner.restore(store(), index, processor());
            assertThat(index.reconcile(store())).isEmpty();
        }
        try (var reader = mail.mcp.index.MailIndexReader.open(connectionDir).orElseThrow()) {
            assertThat(reader.cards("f1", 0, 10).getFirst().read()).isFalse();
            assertThat(reader.cards("f1", 0, 10).getFirst().flagged()).isTrue();
        }
        assertThat(content(key)).isEqualTo(before);
    }

    @Test void runAfterACompletedRunReadsMetadataOfChangedMessagesOnly() throws Exception {
        source.putFolder("a", "A", "7", "1", "2", "3");
        for (String ref : List.of("1", "2", "3")) { source.flags("a", ref, false, false); }
        source.putFolder("b", "B", "7", "4");
        run();
        String untouched = refs("f1").get("2");
        Path meta = store().messageDir(untouched).resolve(MessageStore.META_FILE);
        String saved = Files.readString(meta);
        Files.writeString(meta, "not JSON: a run after a completed run must not open this file");

        source.flags("a", "1", true, false);
        source.putFolder("b", "B", "7"); // one removal in another folder
        source.resetCounts();
        assertThat(run()).contains(new FolderProgress("B", 0, 0, 1, false, true));
        assertThat(store().readMeta(refs("f1").get("1")).orElseThrow().read()).isTrue();
        assertThat(source.metadataCalls).isZero();

        // After a run that did not complete, every meta.json is compared with the index again.
        store().writeSyncStatus(new mail.mcp.model.SyncStatus("failed", 1, Instant.now(), Instant.now(),
                List.of(), "synthetic", false, "downloading"));
        assertThatThrownBy(this::run).isInstanceOf(RuntimeException.class);
        Files.writeString(meta, saved);
        run();
        assertThat(store().readSyncStatus().orElseThrow().state()).isEqualTo("completed");
    }

    @Test void missingFlagDataDoesNotClearKnownValues() {
        source.putFolder("a", "A", "7", "1", "2");
        source.flags("a", "1", true, true);
        source.flags("a", "2", false, true);
        source.markTooLarge("a", "2");
        run();
        String key = refs("f1").get("1");
        var failed = store().readMeta(refs("f1").get("2")).orElseThrow();
        assertThat(failed.read()).isFalse();
        assertThat(failed.flagged()).isTrue();
        source.flags("a", "1", null, null);
        source.missingMetadata.add("a/2");
        source.resetCounts();
        run();
        assertThat(store().readMeta(key).orElseThrow().read()).isTrue();
        assertThat(store().readMeta(key).orElseThrow().flagged()).isTrue();
        assertThat(store().readMeta(failed.key())).contains(failed);
        source.flags("a", "1", false, null);
        run();
        assertThat(store().readMeta(key).orElseThrow().read()).isFalse();
        assertThat(store().readMeta(key).orElseThrow().flagged()).isTrue();
        source.flags("a", "1", null, false);
        run();
        assertThat(store().readMeta(key).orElseThrow().read()).isFalse();
        assertThat(store().readMeta(key).orElseThrow().flagged()).isFalse();
        assertThat(source.downloadCalls).isZero();
    }

    @Test void moveUsesDestinationFlagsWithoutChangingItsIdentityMatch() throws Exception {
        String key = seedMove(false);
        source.flags("a", "1", true, true);
        run();
        var before = store().readMeta(key).orElseThrow();
        var bytes = content(key);
        moveRemote();
        source.flags("b", "2", false, false);
        source.resetCounts();
        assertThat(run()).allSatisfy(p -> {
            assertThat(p.downloaded()).isZero(); assertThat(p.failed()).isZero(); assertThat(p.removed()).isZero();
        });
        var moved = store().readMeta(key).orElseThrow();
        assertThat(moved.folderKey()).isEqualTo("f2");
        assertThat(moved.ref()).isEqualTo("2");
        assertThat(moved.fingerprint()).isEqualTo(IDENTITY);
        assertThat(moved.read()).isFalse();
        assertThat(moved.flagged()).isFalse();
        assertThat(moved.downloadedAt()).isEqualTo(before.downloadedAt());
        assertThat(moved.sha256()).isEqualTo(before.sha256());
        assertThat(content(key)).isEqualTo(bytes);
        assertThat(source.downloadCalls).isZero();
    }

    @Test void uidValidityResetDoesNotInheritOldUidFlags() {
        source.putFolder("a", "A", "7", "1", "2");
        source.flags("a", "1", true, true);
        source.flags("a", "2", true, true);
        run();
        var old = store().keys();
        source.putFolder("a", "A", "8", "1", "2");
        source.flags("a", "1", null, null);
        source.flags("a", "2", false, false);
        source.resetCounts();
        assertThat(run()).containsExactly(new FolderProgress("A", 2, 0, 2, true, true));
        assertThat(store().keys()).doesNotContainAnyElementsOf(old);
        var unknown = store().readMeta(refs("f1").get("1")).orElseThrow();
        var cleared = store().readMeta(refs("f1").get("2")).orElseThrow();
        assertThat(unknown.read()).isNull(); assertThat(unknown.flagged()).isNull();
        assertThat(cleared.read()).isFalse(); assertThat(cleared.flagged()).isFalse();
        assertThat(source.downloadCalls).isEqualTo(2);
    }

    @Test void labelsAreStoredAndRefreshedWithoutDownload() throws Exception {
        source.putFolder("all", "All Mail", "7", "1");
        source.stableIdAndLabels("all", "1", "900", "Inbox", "Starred");
        run();
        String key = refs("f1").get("1");
        var before = content(key);
        var first = store().readMeta(key).orElseThrow();
        assertThat(first.stableId()).isEqualTo("900");
        assertThat(first.labels()).containsExactly("Inbox", "Starred");
        try (var reader = mail.mcp.index.MailIndexReader.open(connectionDir).orElseThrow()) {
            assertThat(reader.cards("f1", 0, 10).getFirst().labels()).containsExactly("Inbox", "Starred");
            assertThat(reader.search("Inbox", mail.mcp.index.SearchField.LABEL, null, 0, 10).total()).isEqualTo(1);
        }

        source.stableIdAndLabels("all", "1", "900", "Sent");
        source.resetCounts();
        assertThat(run()).allSatisfy(progress -> {
            assertThat(progress.downloaded()).isZero();
            assertThat(progress.removed()).isZero();
        });
        assertThat(source.downloadCalls).isZero();
        var updated = store().readMeta(key).orElseThrow();
        assertThat(updated.labels()).containsExactly("Sent");
        assertThat(updated.sha256()).isEqualTo(first.sha256());
        assertThat(updated.downloadedAt()).isEqualTo(first.downloadedAt());
        assertThat(content(key)).isEqualTo(before);
        try (var reader = mail.mcp.index.MailIndexReader.open(connectionDir).orElseThrow()) {
            assertThat(reader.cards("f1", 0, 10).getFirst().labels()).containsExactly("Sent");
            assertThat(reader.search("Sent", mail.mcp.index.SearchField.LABEL, null, 0, 10).total()).isEqualTo(1);
        }
    }

    @Test void uidValidityResetReusesMessagesByStableId() throws Exception {
        source.putFolder("all", "All Mail", "7", "1");
        source.stableIdAndLabels("all", "1", "900", "Inbox");
        run();
        String key = refs("f1").get("1");
        var old = store().readMeta(key).orElseThrow();
        var bytes = content(key);

        source.putFolder("all", "All Mail", "8", "2");
        source.stableIdAndLabels("all", "2", "900", "Inbox", "Pending");
        source.resetCounts();
        assertThat(run()).containsExactly(new FolderProgress("All Mail", 0, 0, 0, true, true));
        assertThat(source.downloadCalls).isZero();
        assertThat(store().keys()).containsExactly(key);
        assertThat(refs("f1")).containsExactlyEntriesOf(Map.of("2", key));
        var reused = store().readMeta(key).orElseThrow();
        assertThat(reused.stableId()).isEqualTo("900");
        assertThat(reused.labels()).containsExactly("Inbox", "Pending");
        assertThat(reused.sha256()).isEqualTo(old.sha256());
        assertThat(reused.downloadedAt()).isEqualTo(old.downloadedAt());
        assertThat(content(key)).isEqualTo(bytes);
        run();
        assertThat(source.downloadCalls).isZero();
        assertThat(store().keys()).containsExactly(key);
    }

    @Test void uidValidityResetReusesMessagesWhoseUidsWereReassigned() throws Exception {
        source.putFolder("all", "All Mail", "7", "1", "2");
        source.stableIdAndLabels("all", "1", "900", "Inbox");
        source.stableIdAndLabels("all", "2", "901", "Sent");
        run();
        String first = refs("f1").get("1");
        String second = refs("f1").get("2");
        var bytes = content(first);

        // The new UIDVALIDITY reuses both UID numbers for the other message.
        source.putFolder("all", "All Mail", "8", "1", "2");
        source.stableIdAndLabels("all", "1", "901", "Sent");
        source.stableIdAndLabels("all", "2", "900", "Inbox");
        source.resetCounts();
        assertThat(run()).containsExactly(new FolderProgress("All Mail", 0, 0, 0, true, true));
        assertThat(source.downloadCalls).isZero();
        assertThat(store().keys()).containsExactlyInAnyOrder(first, second);
        assertThat(refs("f1")).containsExactlyInAnyOrderEntriesOf(Map.of("1", second, "2", first));
        assertThat(content(first)).isEqualTo(bytes);
    }

    @Test void stableIdMovesAcrossFoldersButARetainedCopyIsStoredSeparately() throws Exception {
        source.putFolder("a", "A", "7", "1");
        source.putFolder("b", "B", "7");
        source.stableIdAndLabels("a", "1", "900", "Inbox");
        run();
        String key = refs("f1").get("1");

        // No fingerprint is observed: the stableId alone identifies the moved message.
        source.putFolder("a", "A", "7");
        source.putFolder("b", "B", "7", "5");
        source.stableIdAndLabels("b", "5", "900", "Work");
        source.resetCounts();
        run();
        assertThat(source.downloadCalls).isZero();
        assertThat(refs("f1")).isEmpty();
        assertThat(refs("f2")).containsExactlyEntriesOf(Map.of("5", key));
        assertThat(store().readMeta(key).orElseThrow().labels()).containsExactly("Work");

        // A second current copy elsewhere is not the same stored message: one directory per remote ref.
        source.putFolder("a", "A", "7", "2");
        source.stableIdAndLabels("a", "2", "900", "Inbox");
        source.resetCounts();
        run();
        assertThat(source.downloadCalls).isEqualTo(1);
        assertThat(store().keys()).hasSize(2).contains(key);
        assertThat(refs("f2")).containsExactlyEntriesOf(Map.of("5", key));
    }

    @Test void missingObservationKeepsStoredLabelsAndStableId() {
        source.putFolder("all", "All Mail", "7", "1");
        source.stableIdAndLabels("all", "1", "900", "Inbox");
        run();
        String key = refs("f1").get("1");
        source.forgetStableIdAndLabels("all", "1");
        source.resetCounts();
        run();
        assertThat(source.downloadCalls).isZero();
        assertThat(store().readMeta(key).orElseThrow().labels()).containsExactly("Inbox");
        assertThat(store().readMeta(key).orElseThrow().stableId()).isEqualTo("900");
    }

    private List<FolderProgress> runEmbedded(EmbeddingService embeddings) {
        List<FolderProgress> progress = new ArrayList<>();
        String version = embeddings.enabled() ? embeddings.vectorVersion() : null;
        try (var index = MailIndex.openWriter(connectionDir, false, version)) {
            new SyncRunner(store(), index, source, processor(), embeddings).run(progress::add);
        }
        return progress;
    }

    private static byte[] multipartMessage(String subject, String body, String attachment) {
        return ("MIME-Version: 1.0\r\nSubject: " + subject
                + "\r\nContent-Type: multipart/mixed; boundary=parts\r\n\r\n"
                + "--parts\r\nContent-Type: text/plain\r\n\r\n" + body + "\r\n"
                + "--parts\r\nContent-Type: text/plain\r\nContent-Disposition: attachment; filename=note.txt\r\n\r\n"
                + attachment + "\r\n--parts--\r\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    }

    @Test void embeddingFailureKeepsLexicalChunks() throws Exception {
        Path modelData = connectionDir.resolve("embedding-data");
        TestEmbeddings.install(modelData, TestEmbeddings.MODEL_ID, "test-v1", 4096, 1, 4);
        var backend = new TestEmbeddings.FakeBackend();
        backend.dimension = 4;
        var failingCalls = new AtomicInteger();
        backend.responder = texts -> {
            if (texts.stream().anyMatch(text -> text.contains("AttachmentBeta"))) {
                failingCalls.incrementAndGet();
                throw new IOException("synthetic isolated embedding failure");
            }
            return TestEmbeddings.batch(texts, backend.dimension, text -> false);
        };
        source.putFolder("inbox", "INBOX", "7", "1", "2");
        source.putMime("inbox", "1", multipartMessage("First", "FirstBodyAlpha", "AttachmentBeta"));
        source.putMime("inbox", "2", FakeMailSource.mime("2"));
        try (var service = TestEmbeddings.create(TestEmbeddings.properties(modelData, TestEmbeddings.MODEL_ID),
                (dir, spec, device, nativeCache) -> backend)) {
            service.prepareIndexing();
            assertThat(runEmbedded(service)).containsExactly(new FolderProgress("INBOX", 2, 0, 0, false, true));
        }
        assertThat(failingCalls.get()).isOne();
        String first = refs("f1", "test-v1").get("1");
        String second = refs("f1", "test-v1").get("2");
        try (var reader = MailIndexReader.open(connectionDir).orElseThrow()) {
            assertThat(reader.search("FirstBodyAlpha", SearchField.BODY, null, 0, 10).hits())
                    .extracting(hit -> hit.card().key()).containsExactly(first);
            assertThat(reader.search("AttachmentBeta", SearchField.ATTACHMENT_TEXT, null, 0, 10).hits())
                    .extracting(hit -> hit.card().key()).containsExactly(first);
            var lexicalBranch = reader.hybrid("FirstBodyAlpha", SearchField.BODY, null, 0, 10, null,
                    DateRange.parse(null, null), null, new float[] {1, 0, 0, 0}, TestSettings.DEFAULTS.search());
            assertThat(lexicalBranch.totalIsExact()).isFalse();
            assertThat(lexicalBranch.hits()).anySatisfy(hit -> {
                assertThat(hit.card().key()).isEqualTo(first);
                assertThat(hit.snippet()).contains("**FirstBodyAlpha**");
            });
            assertThat(reader.passage(first, null, 0, 1).text()).isEqualTo("FirstBodyAlpha");
            assertThat(reader.passage(first, "1__note.txt", 0, 1).text()).isEqualTo("AttachmentBeta");
        }
        try (var directory = org.apache.lucene.store.FSDirectory.open(connectionDir.resolve("index"));
             var raw = org.apache.lucene.index.DirectoryReader.open(directory)) {
            var searcher = new org.apache.lucene.search.IndexSearcher(raw);
            var nearest = searcher.search(new org.apache.lucene.search.KnnFloatVectorQuery("vector",
                    new float[] {1, 0, 0, 0}, 10), 10);
            assertThat(nearest.scoreDocs).isNotEmpty();
            var owners = java.util.Arrays.stream(nearest.scoreDocs).map(hit -> {
                try { return raw.storedFields().document(hit.doc).get("owner"); }
                catch (IOException e) { throw new UncheckedIOException(e); }
            }).toList();
            assertThat(owners).containsOnly(second).doesNotContain(first);
            assertThat(searcher.count(new org.apache.lucene.search.TermQuery(
                    new org.apache.lucene.index.Term("owner", first)))).isEqualTo(3); // MESSAGE + 2 CHUNK
            assertThat(searcher.count(new org.apache.lucene.search.TermQuery(
                    new org.apache.lucene.index.Term("owner", second)))).isEqualTo(2); // MESSAGE + 1 CHUNK
        }
    }

    @Test void unchangedSyncDoesNotRetryEmbedding() throws Exception {
        Path modelData = connectionDir.resolve("embedding-data-no-retry");
        TestEmbeddings.install(modelData, TestEmbeddings.MODEL_ID, "test-v1", 4096, 1, 4);
        var backend = new TestEmbeddings.FakeBackend();
        backend.dimension = 4;
        var calls = new AtomicInteger();
        backend.responder = texts -> {
            calls.incrementAndGet();
            throw new IOException("synthetic isolated embedding failure");
        };
        source.putFolder("inbox", "INBOX", "7", "1");
        source.putMime("inbox", "1", multipartMessage("Retry", "FailureOnlyBody", "FailureOnlyAttachment"));
        var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(SyncRunner.class);
        var appender = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try (var service = TestEmbeddings.create(TestEmbeddings.properties(modelData, TestEmbeddings.MODEL_ID),
                (dir, spec, device, nativeCache) -> backend)) {
            service.prepareIndexing();
            runEmbedded(service);
            assertThat(calls.get()).as("one attempt for the failed message, no retry").isOne();
            var warnings = appender.list.stream()
                    .filter(event -> event.getLevel() == ch.qos.logback.classic.Level.WARN).toList();
            assertThat(warnings).hasSize(1);
            assertThat(warnings.getFirst().getFormattedMessage())
                    .contains("indexed its chunks without vectors")
                    .doesNotContain("FailureOnlyBody", "FailureOnlyAttachment", "Retry");
            int documentsBefore;
            try (var directory = org.apache.lucene.store.FSDirectory.open(connectionDir.resolve("index"));
                 var raw = org.apache.lucene.index.DirectoryReader.open(directory)) {
                documentsBefore = raw.numDocs();
            }
            source.resetCounts();
            runEmbedded(service);
            assertThat(source.downloadCalls).isZero();
            assertThat(calls.get()).as("an empty delta does not retry a failed embedding").isOne();
            assertThat(appender.list.stream()
                    .filter(event -> event.getLevel() == ch.qos.logback.classic.Level.WARN)).hasSize(1);
            try (var directory = org.apache.lucene.store.FSDirectory.open(connectionDir.resolve("index"));
                 var raw = org.apache.lucene.index.DirectoryReader.open(directory)) {
                assertThat(raw.numDocs()).as("no duplicate chunks").isEqualTo(documentsBefore);
            }
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

}
