package mail.mcp.index;

import mail.mcp.TestSettings;
import mail.mcp.config.JsonConfig;
import mail.mcp.mime.MimeReader;
import mail.mcp.model.MessageMeta;
import mail.mcp.model.MessageState;
import mail.mcp.model.SearchHit;
import mail.mcp.store.MessageStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static mail.mcp.TestSettings.INDEXING;
import static org.assertj.core.api.Assertions.assertThat;

class AttachmentSnippetTest {
    @TempDir Path dir;
    private MessageStore store;

    @BeforeEach void prepare() {
        store = new MessageStore(dir, new JsonConfig().mailMcpObjectMapper());
    }

    @Test void attachmentOnlyMatchUsesSavedMarkdown() throws Exception {
        for (String body : new String[] { "Unrelated body context.", null }) {
            String key = put(body, "f1", new Part("first.txt", "Unrelated attachment."),
                    new Part("report.pdf", "The needle appears in this saved Markdown."));
            try (var reader = MailIndexReader.open(dir).orElseThrow()) {
                assertThat(reader.current()).isTrue();
                assertThat(MailIndex.SCHEMA).isEqualTo("6");
                for (var field : List.of(SearchField.ANY, SearchField.ATTACHMENT_TEXT)) {
                    var hit = reader.search("needle", field, null, 0, 20).hits().stream()
                            .filter(h -> h.card().key().equals(key)).findFirst().orElseThrow();
                    assertAttachment(hit, "2__report.pdf", "report.pdf", "**needle**");
                }
                assertThat(reader.search("needle", SearchField.ATTACHMENT_TEXT, null, 0, 20,
                        String::toUpperCase).hits()).allSatisfy(h -> assertThat(h.snippet()).contains("**NEEDLE**"));
            }
        }
    }

    @Test void bodyMatchWinsOnlyWhenItsFieldIsEligible() throws Exception {
        put("Body needle passage.", "f1", new Part("a.txt", "Attachment needle passage."));
        try (var reader = MailIndexReader.open(dir).orElseThrow()) {
            for (var field : List.of(SearchField.ANY, SearchField.BODY)) {
                var hit = reader.search("needle", field, null, 0, 20).hits().getFirst();
                assertThat(hit.snippet()).contains("Body **needle**");
                assertThat(hit.snippetAttachmentFile()).isNull();
                assertThat(hit.snippetAttachmentName()).isNull();
            }
            assertAttachment(reader.search("needle", SearchField.ATTACHMENT_TEXT, null, 0, 20)
                    .hits().getFirst(), "1__a.txt", "a.txt", "Attachment **needle**");
        }
        String literal = put("Unrelated **note** in the body.", "f1", new Part("b.txt", "Attachment needle."));
        try (var reader = MailIndexReader.open(dir).orElseThrow()) {
            var hit = reader.search("needle", SearchField.ANY, null, 0, 20).hits().stream()
                    .filter(h -> h.card().key().equals(literal)).findFirst().orElseThrow();
            assertAttachment(hit, "1__b.txt", "b.txt", "**needle**");
        }
    }

    @Test void firstMatchingAttachmentUsesMimeOrderAndExactFile() throws Exception {
        List<Part> parts = new ArrayList<>();
        for (int i = 1; i <= 10; i++) {
            parts.add(new Part("duplicate.txt", i == 2 || i == 10 ? "needle" : "Unrelated."));
        }
        parts.add(new Part(null, "nameless"));
        parts.add(new Part("bad/name?.txt", "unsafe"));
        parts.add(new Part("notes.md", "markdown"));
        parts.add(new Part("", "blankname"));
        String key = put("Body context.", "f1", parts.toArray(Part[]::new));
        // An arbitrary sidecar is not a MIME attachment candidate.
        Files.writeString(store.messageDir(key).resolve("attachments/0__fake.md"), "needle");
        try (var reader = MailIndexReader.open(dir).orElseThrow()) {
            assertAttachment(first(reader, "needle"), "2__duplicate.txt", "duplicate.txt", "**needle**");
            assertAttachment(first(reader, "nameless"), "11__part", "11__part", "**nameless**");
            assertAttachment(first(reader, "unsafe"), "12__bad_name_.txt", "bad/name?.txt", "**unsafe**");
            assertAttachment(first(reader, "markdown"), "13__notes.md", "notes.md", "**markdown**");
            assertAttachment(first(reader, "blankname"), "14__", "14__", "**blankname**");
        }
        assertThat(store.messageDir(key).resolve("attachments/13__notes.md.md")).doesNotExist();
        assertThat(store.messageDir(key).resolve("attachments/13__notes.md")).isRegularFile();
    }

    @Test void attachmentHighlightUsesMorphologyAndPhrasePositions() throws Exception {
        put("Unrelated body.", "f1", new Part("early.txt", "Beta alpha. Договоры поставки. Reporting results."),
                new Part("later.txt", "Alpha beta is the phrase."));
        try (var reader = MailIndexReader.open(dir).orElseThrow()) {
            assertAttachment(first(reader, "договорами"), "1__early.txt", "early.txt", "**Договоры**");
            assertAttachment(first(reader, "reports"), "1__early.txt", "early.txt", "**Reporting**");
            assertAttachment(first(reader, "\"alpha beta\""), "2__later.txt", "later.txt", "**Alpha** **beta**");
        }
    }

    @Test void splitQueryTermsRequireOneAttachment() throws Exception {
        put("alpha", "f1", new Part("one.txt", "alpha"), new Part("two.txt", "beta"));
        try (var reader = MailIndexReader.open(dir).orElseThrow()) {
            for (var field : List.of(SearchField.ANY, SearchField.ATTACHMENT_TEXT)) {
                assertThat(reader.search("alpha beta", field, null, 0, 20).total()).isZero();
                assertThat(reader.search("\"alpha beta\"", field, null, 0, 20).total()).isZero();
            }
        }
    }

    @Test void opensMatchedAttachmentChunk() throws Exception {
        String key = put("other", "f1", new Part("same.txt", "nothing"),
                new Part("same.txt", "start ".repeat((TestSettings.CHUNK_SIZE / 6) + 10) + "\n## Details\nTarget passage"));
        Files.delete(store.messageDir(key).resolve(MessageStore.MESSAGE_FILE));
        try (var reader = MailIndexReader.open(dir).orElseThrow()) {
            var hit = first(reader, "target");
            assertAttachment(hit, "2__same.txt", "same.txt", "**Target**");
            assertThat(hit.snippetChunk()).isEqualTo(2);
            assertThat(hit.breadcrumb()).isEqualTo("Details");
            var catalog = reader.entry(key).catalog();
            var passage = reader.passage(key, hit.snippetAttachmentFile(), hit.snippetChunk(), catalog.count("2__same.txt"));
            assertThat(passage.text()).isEqualTo("## Details\nTarget passage");
        }
    }

    @Test void rendersOnlyReturnedHits() throws Exception {
        for (int i = 0; i < 3; i++) { put(null, "f1", new Part("test.txt", "needle " + i)); }
        try (var reader = MailIndexReader.open(dir).orElseThrow()) {
            var rendered = new ArrayList<String>();
            var page = reader.search("needle", SearchField.ATTACHMENT_TEXT, null, 1, 1,
                    text -> { rendered.add(text); return text; });
            assertThat(page.total()).isEqualTo(3);
            assertThat(rendered).hasSize(1);
            assertThat(page.hits()).containsExactly(reader.search("needle", SearchField.ATTACHMENT_TEXT, null, 0, 3).hits().get(1));
        }
    }

    @Test void lateAttachmentMatchIsHighlighted() throws Exception {
        put("Body context.", "f1", new Part("late.txt", "Unrelated sentence. ".repeat(800)
                + "The needle is far beyond the default prefix."));
        try (var reader = MailIndexReader.open(dir).orElseThrow()) {
            assertAttachment(first(reader, "needle"), "1__late.txt", "late.txt", "**needle**");
        }
    }

    @Test void snippetComesFromArchiveEntry() throws Exception {
        var bytes = new java.io.ByteArrayOutputStream();
        try (var zip = new java.util.zip.ZipOutputStream(bytes)) {
            zip.putNextEntry(new java.util.zip.ZipEntry("folder/report.txt"));
            zip.write("The archive needle is searchable.".getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        String key = store.newKey();
        var directory = store.createMessageDir(key);
        Files.writeString(directory.resolve(MessageStore.MESSAGE_FILE),
                "Content-Type: application/zip\r\nContent-Disposition: attachment; filename=archive.zip\r\n"
                        + "Content-Transfer-Encoding: base64\r\n\r\n"
                        + java.util.Base64.getEncoder().encodeToString(bytes.toByteArray()));
        var result = new mail.mcp.sync.MessageProcessor(store, new mail.mcp.convert.Pandoc("unused"), INDEXING)
                .process(meta(key, "f1"));
        try (var writer = MailIndex.openWriter(dir)) {
            writer.put(result.meta(), result.message(), result.chunks());
            writer.commit();
        }
        try (var reader = MailIndexReader.open(dir).orElseThrow()) {
            for (var field : List.of(SearchField.ANY, SearchField.ATTACHMENT_TEXT)) {
                var page = reader.search("needle", field, null, 0, 20);
                assertThat(page.total()).isEqualTo(1);
                assertAttachment(page.hits().getFirst(), "2__report.txt", "folder/report.txt", "**needle**");
            }
            assertThat(reader.search("report", SearchField.ATTACHMENT_NAME, null, 0, 20).total()).isEqualTo(1);
        }
    }

    @Test void snippetComesFromOutlookEntry() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(mail.mcp.convert.PandocTest.pandocAvailable());
        for (String id : new String[]{"M09", "M10"}) {
            String key = store.newKey();
            var directory = store.createMessageDir(key);
            Files.copy(mail.mcp.OutlookFixtures.fixture(id), directory.resolve(MessageStore.MESSAGE_FILE));
            var processed = new mail.mcp.sync.MessageProcessor(store, new mail.mcp.convert.Pandoc("pandoc"), INDEXING)
                    .process(meta(key, "f1"));
            try (var writer = MailIndex.openWriter(dir)) {
                writer.put(processed.meta(), processed.message(), processed.chunks());
                writer.commit();
            }
            var child = processed.message().attachments().getLast();
            // A child-only word must attribute the passage to the document, not its container.
            String query = id.equals("M09") ? "архива" : "вложение";
            try (var reader = MailIndexReader.open(dir).orElseThrow()) {
                var hit = reader.search(query, SearchField.ATTACHMENT_TEXT, null, 0, 20).hits().stream()
                        .filter(h -> h.card().key().equals(key)).findFirst().orElseThrow();
                assertAttachment(hit, child.file(), child.name(), "**");
                assertThat(hit.snippet()).containsIgnoringCase(query);
                assertThat(child.parent()).isNotNull();
                assertThat(MailIndex.SCHEMA).isEqualTo("6");
            }
        }
    }

    @Test void snippetComesFromLegacyOfficeInsideContainers() throws Exception {
        byte[] xls = mail.mcp.LegacyOfficeFixtures.xls("Уникальный cobaltneedle в ячейке");
        byte[] archive = mail.mcp.LegacyOfficeFixtures.zip("folder/ledger.xls", xls);
        byte[] msg = mail.mcp.OutlookFixtures.msg("Container subject", "Unrelated container body",
                new mail.mcp.OutlookFixtures.Child("archive.zip", archive));
        String key = store.newKey();
        var directory = store.createMessageDir(key);
        var eml = directory.resolve(MessageStore.MESSAGE_FILE);
        Files.write(eml, mail.mcp.OutlookFixtures.eml("message.msg", "application/vnd.ms-outlook", msg));
        var processed = new mail.mcp.sync.MessageProcessor(store, new mail.mcp.convert.Pandoc("unused"), INDEXING)
                .process(meta(key, "f1"));
        assertThat(processed.meta().state()).isEqualTo(MessageState.CONVERTED);
        assertThat(processed.message().attachments()).extracting(a -> a.file())
                .containsExactly("1__message.msg", "2__archive.zip", "3__ledger.xls");
        assertThat(processed.message().attachments()).extracting(a -> a.parent())
                .containsExactly(null, "1__message.msg", "2__archive.zip");
        assertThat(directory.resolve("attachments/3__ledger.xls")).hasBinaryContent(xls);
        assertThat(directory.resolve("attachments/1__message.msg")).hasBinaryContent(msg);
        try (var writer = MailIndex.openWriter(dir)) {
            writer.put(processed.meta(), processed.message(), processed.chunks());
            writer.commit();
        }
        try (var reader = MailIndexReader.open(dir).orElseThrow()) {
            for (var field : List.of(SearchField.ANY, SearchField.ATTACHMENT_TEXT)) {
                var page = reader.search("cobaltneedle", field, null, 0, 20);
                assertThat(page.total()).isEqualTo(1);
                assertAttachment(page.hits().getFirst(), "3__ledger.xls", "folder/ledger.xls", "**cobaltneedle**");
            }
            assertThat(MailIndex.SCHEMA).isEqualTo("6");
        }
    }

    private SearchHit first(MailIndexReader reader, String query) {
        return reader.search(query, SearchField.ATTACHMENT_TEXT, null, 0, 20).hits().getFirst();
    }

    private static void assertAttachment(SearchHit hit, String file, String name, String text) {
        assertThat(hit.snippet()).contains(text);
        assertThat(hit.snippetAttachmentFile()).isEqualTo(file);
        assertThat(hit.snippetAttachmentName()).isEqualTo(name);
    }

    private String put(String body, String folder, Part... parts) throws Exception {
        String key = store.newKey();
        Path directory = store.createMessageDir(key);
        var eml = new StringBuilder("Subject: Example\r\nFrom: Sender <sender@example.com>\r\n"
                + "To: Recipient <recipient@example.com>\r\nMIME-Version: 1.0\r\n"
                + "Content-Type: multipart/mixed; boundary=synthetic\r\n\r\n");
        if (body != null) {
            eml.append("--synthetic\r\nContent-Type: text/plain; charset=UTF-8\r\n\r\n").append(body).append("\r\n");
        }
        for (var part : parts) {
            eml.append("--synthetic\r\nContent-Type: application/octet-stream\r\nContent-Disposition: attachment");
            if (part.name() != null) { eml.append("; filename=\"").append(part.name()).append('"'); }
            eml.append("\r\n\r\nSynthetic binary\r\n");
        }
        eml.append("--synthetic--\r\n");
        var mime = directory.resolve(MessageStore.MESSAGE_FILE);
        Files.writeString(mime, eml, StandardCharsets.UTF_8);
        var message = MimeReader.read(mime, null).message();
        var attachments = Files.createDirectory(directory.resolve(MessageStore.ATTACHMENTS_DIR));
        var chunks = new ArrayList<>(mail.mcp.convert.MarkdownChunker.split(null, body, TestSettings.CHUNK_SIZE));
        for (int i = 0; i < parts.length; i++) {
            String file = message.attachments().get(i).file();
            Files.writeString(attachments.resolve(file), parts[i].text());
            chunks.addAll(mail.mcp.convert.MarkdownChunker.split(file, parts[i].text(), TestSettings.CHUNK_SIZE));
        }
        try (var writer = MailIndex.openWriter(dir)) {
            writer.put(meta(key, folder), message, chunks);
            writer.commit();
        }
        return key;
    }

    private static MessageMeta meta(String key, String folder) {
        return new MessageMeta(key, folder, "INBOX", key, 0, null, Instant.parse("2026-10-26T00:00:00Z"),
                MessageState.CONVERTED, null);
    }

    private record Part(String name, String text) { }
}
