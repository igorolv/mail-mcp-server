package mail.mcp.cli;

import mail.mcp.TestSettings;
import mail.mcp.config.MailMcpProperties;
import mail.mcp.connections.MailConnection;
import mail.mcp.connections.MailConnectionFactory;
import mail.mcp.embedding.TestEmbeddings;
import mail.mcp.index.MailIndex;
import mail.mcp.source.ews.EwsAuthenticationException;
import mail.mcp.source.ews.EwsException;
import mail.mcp.source.ews.EwsOperation;
import mail.mcp.source.ews.EwsResponseException;
import mail.mcp.source.ews.EwsSoapFaultException;
import mail.mcp.source.ews.EwsTransportException;
import mail.mcp.source.imap.ImapException;
import mail.mcp.source.oauth.OAuthException;
import mail.mcp.sync.FakeMailSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.IntStream;

import static mail.mcp.TestSettings.INDEXING;
import static org.assertj.core.api.Assertions.assertThat;

class MailSyncCommandTest {
    @TempDir Path temp;
    private final ByteArrayOutputStream output = new ByteArrayOutputStream();
    private final MailConnectionFactory neverConnect = d -> { throw new AssertionError("Must not connect"); };

    private MailMcpProperties properties() {
        return TestSettings.properties(temp.toString(), "none", "cpu");
    }

    private int run(MailConnectionFactory factory, String... args) {
        return new MailSyncCommand(CliFixtures.registry(properties(), factory), CliFixtures.MAPPER,
                () -> new mail.mcp.convert.Pandoc("pandoc"), TestSettings.disabled(), INDEXING).run(args,
                new PrintStream(output, true, StandardCharsets.UTF_8));
    }

    private String output() { return output.toString(StandardCharsets.UTF_8); }

    private void imapConnection() throws IOException {
        Files.writeString(temp.resolve("connections.json"), """
                {"connections":{"test":{"type":"imap","host":"imap.example.com",
                "username":"user@example.com","password":"${TEST_CREDENTIAL}"}}}
                """);
    }

    @Test void helpAndWrongArgumentsNeverLoadConfiguration() throws Exception {
        Files.writeString(temp.resolve("connections.json"), "not JSON");
        assertThat(run(neverConnect, "--help")).isZero();
        assertThat(run(neverConnect, "-h")).isZero();
        assertThat(run(neverConnect)).isEqualTo(2);
        assertThat(run(neverConnect, "one", "two")).isEqualTo(2);
        assertThat(output()).isEqualTo(("Usage: java -jar mail-mcp-server.jar mail-sync <connection>"
                + System.lineSeparator() + "Run by the user only; signs in to a real mailbox."
                + System.lineSeparator()).repeat(4));
    }

    @Test void unknownConnectionNeverSignsIn() throws Exception {
        imapConnection();
        assertThat(run(neverConnect, "unknown")).isEqualTo(2);
        Files.writeString(temp.resolve("connections.json"), """
                {"connections":{"test":{"type":"imap"}}}
                """);
        assertThat(run(neverConnect, "test")).isEqualTo(2);
        assertThat(output()).contains("RESULT: FAILED (choose one valid connection by name)");
        assertThat(temp.resolve("test/index")).doesNotExist();
    }

    @Test void ewsFailuresUseFixedMessagesAndExitCodes() throws Exception {
        Files.writeString(temp.resolve("connections.json"), """
                {"connections":{"work":{"type":"ews","url":"https://webmail.example.com/EWS/Exchange.asmx",
                "username":"user","password":"${TEST_CREDENTIAL}"}}}
                """);
        assertThat(run(d -> { throw new EwsAuthenticationException("webmail.example.com rejected user", "NTLM"); },
                "work")).isEqualTo(3);
        assertThat(output()).contains("RESULT: FAILED (EWS sign-in rejected; check the connection locally before the next run)")
                .doesNotContain("webmail.example.com");
        output.reset();
        assertThat(run(d -> { throw new EwsSoapFaultException(EwsOperation.SYNC_FOLDER_ITEMS,
                "s:Server", "webmail.example.com is busy", "ErrorServerBusy"); }, "work")).isEqualTo(4);
        assertThat(output()).contains("RESULT: FAILED (EWS error: ErrorServerBusy)")
                .doesNotContain("webmail.example.com");
        output.reset();
        assertThat(run(d -> { throw new EwsTransportException("Cannot contact webmail.example.com",
                new UnknownHostException("webmail.example.com")); }, "work")).isEqualTo(4);
        assertThat(output()).contains("RESULT: FAILED (EWS connection failed: server name not found;")
                .doesNotContain("webmail.example.com");
        for (var failure : new EwsException[]{
                new EwsResponseException(EwsOperation.SYNC_FOLDER_ITEMS, "ErrorAccessDenied", "webmail.example.com"),
                new EwsResponseException(EwsOperation.SYNC_FOLDER_ITEMS, null, "webmail.example.com"),
                new EwsSoapFaultException(EwsOperation.SYNC_FOLDER_ITEMS, "s:Server", "webmail.example.com", null)}) {
            output.reset();
            assertThat(run(d -> { throw failure; }, "work")).isEqualTo(4);
            String code = failure instanceof EwsResponseException response && response.responseCode() != null
                    ? response.responseCode() : failure.getClass().getSimpleName();
            assertThat(output()).contains("RESULT: FAILED (EWS error: " + code + ")")
                    .doesNotContain("webmail.example.com");
        }
        assertThat(temp.resolve("work/index")).doesNotExist();
    }

    @Test void lockedIndexStopsBeforeSignIn() throws Exception {
        imapConnection();
        var source = new FakeMailSource();
        try (var index = MailIndex.openWriter(temp.resolve("test"))) {
            assertThat(run(d -> new MailConnection(d, () -> source), "test")).isEqualTo(5);
            assertThat(index.keys()).isEmpty();
        }
        assertThat(source.foldersCalls).isZero();
        assertThat(source.changesCalls).isZero();
        assertThat(source.downloadCalls).isZero();
        assertThat(output()).contains("RESULT: FAILED (Connection is being synchronized by another process)");
    }

    @Test void missingPandocStopsBeforeSignIn() throws Exception {
        imapConnection();
        var command = new MailSyncCommand(CliFixtures.registry(properties(), neverConnect), CliFixtures.MAPPER,
                () -> { throw new mail.mcp.convert.PandocException("pandoc not found on PATH"); },
                TestSettings.disabled(), INDEXING);
        assertThat(command.run(new String[]{"test"}, new PrintStream(output, true, StandardCharsets.UTF_8)))
                .isEqualTo(2);
        assertThat(output()).contains("RESULT: FAILED (pandoc not found; check PATH or mail-mcp.conversion.pandoc-executable)");
        assertThat(temp.resolve("test/index")).doesNotExist();
    }

    @Test void successfulRunPrintsFoldersAndTotals() throws Exception {
        imapConnection();
        var source = new FakeMailSource();
        source.putFolder("inbox", "INBOX", "7",
                IntStream.rangeClosed(1, 101).mapToObj(String::valueOf).toArray(String[]::new));
        source.putFolder("archive", "Archive", "9", "1");
        source.markTooLarge("archive", "1");
        MailConnectionFactory factory = d -> new MailConnection(d, () -> source);
        assertThat(run(factory, "test")).isZero();
        assertThat(output().lines().toList()).containsExactly(
                "Mail sync (read-only; one sign-in attempt)",
                "Connection: test (imap, app-password; address and credentials hidden)",
                "  Checking every saved message against the index (last run not recorded as completed)",
                "  Signing in and listing folders",
                "  Checking changes: 2 folders",
                "  INBOX: 101 new, 0 gone",
                "  Archive: 1 new, 0 gone",
                "  Applying moves and flag changes",
                "  INBOX: 100 downloaded, 0 failed, 0 removed (in progress)",
                "  INBOX: 101 downloaded, 0 failed, 0 removed",
                "  Archive: 0 downloaded, 1 failed, 0 removed",
                "RESULT: OK (2 folders, 101 downloaded, 1 failed, 0 removed)");
        output.reset();
        source.resetCounts();
        source.putFolder("inbox", "INBOX", "8", "1");
        source.removeFolder("archive");
        assertThat(run(factory, "test")).isZero();
        assertThat(output().lines().toList()).containsExactly(
                "Mail sync (read-only; one sign-in attempt)",
                "Connection: test (imap, app-password; address and credentials hidden)",
                "  Checking saved messages against the index",
                "  Signing in and listing folders",
                "  Checking changes: 1 folders",
                "  INBOX: 1 new, 101 gone",
                "  Applying moves and flag changes",
                "  Archive: 0 downloaded, 0 failed, 1 removed",
                "  INBOX: 1 downloaded, 0 failed, 101 removed, folder reset",
                "RESULT: OK (2 folders, 1 downloaded, 0 failed, 102 removed)");
        assertThat(source.downloadCalls).isEqualTo(1);
    }

    @Test void folderGoneDuringTheRunIsReportedAndTheRunSucceeds() throws Exception {
        imapConnection();
        var source = new FakeMailSource();
        source.putFolder("inbox", "INBOX", "7", "1", "2");
        source.putFolder("archive", "Archive", "9", "3");
        source.folderGoneOnDownload(2);
        assertThat(run(d -> new MailConnection(d, () -> source), "test")).isZero();
        assertThat(output().lines().toList()).contains(
                "  INBOX: 1 downloaded, 0 failed, 0 removed, gone from the server during the run",
                "  Archive: 1 downloaded, 0 failed, 0 removed",
                "RESULT: OK (2 folders, 2 downloaded, 0 failed, 0 removed)");
    }

    @Test void configurationErrorsWithholdRawValues() throws Exception {
        Files.writeString(temp.resolve("connections.json"), """
                {"connections":{"test":{"type":"imap","password":{"private":"SYNTHETIC_PRIVATE_VALUE"}}}}
                """);
        assertThat(run(neverConnect, "test")).isEqualTo(2);
        assertThat(output()).contains("RESULT: FAILED (invalid connections configuration; check the file locally)")
                .doesNotContain("SYNTHETIC_PRIVATE_VALUE");
    }

    @Test void preparesSelectedModelBeforeOpeningSource() throws Exception {
        Files.writeString(temp.resolve("connections.json"), """
                {"connections":{"test":{"type":"imap","host":"imap.example.com",
                "username":"user@example.com","password":"${TEST_CREDENTIAL}"}}}
                """);
        TestEmbeddings.install(temp, TestEmbeddings.MODEL_ID, "test-v1", 4096, 1, 4);
        var backend = new TestEmbeddings.FakeBackend();
        backend.dimension = 4;
        var loads = new java.util.concurrent.atomic.AtomicInteger();
        var properties = TestSettings.properties(temp.toString(), TestEmbeddings.MODEL_ID, "cpu");
        try (var embeddings = properties.embeddingService((dir, spec, device, nativeCache) -> {
            loads.incrementAndGet();
            return backend;
        })) {
            var source = new FakeMailSource();
            source.putFolder("inbox", "INBOX", "7");
            MailConnectionFactory factory = d -> {
                assertThat(loads.get()).as("model prepared before opening the source").isEqualTo(1);
                return new MailConnection(d, () -> source);
            };
            assertThat(new MailSyncCommand(CliFixtures.registry(properties, factory), CliFixtures.MAPPER,
                    () -> new mail.mcp.convert.Pandoc("unused"), embeddings, INDEXING).run(new String[] {"test"},
                    new PrintStream(output, true, StandardCharsets.UTF_8))).isZero();
            assertThat(loads.get()).isEqualTo(1);
            assertThat(output()).contains("  Preparing embedding model", "  Embedded 0 chunks (0 truncated)");
        }
    }

    @Test void failuresUseFixedMessagesAndExitCodes() throws Exception {
        imapConnection();
        for (var kind : ImapException.Kind.values()) {
            var failure = new ImapException(kind);
            assertThat(run(d -> { throw failure; }, "test"))
                    .isEqualTo(kind == ImapException.Kind.AUTHENTICATION ? 3 : 4);
            assertThat(output()).contains("RESULT: FAILED (" + failure.getMessage() + ")");
            output.reset();
        }
        var oauth = new OAuthException(OAuthException.Kind.AUTHORIZE);
        assertThat(run(d -> { throw oauth; }, "test")).isEqualTo(2);
        assertThat(output()).contains("RESULT: FAILED (" + oauth.getMessage() + ")");
        output.reset();
        assertThat(run(d -> { throw new UncheckedIOException(new IOException("SYNTHETIC_PRIVATE_VALUE")); },
                "test")).isEqualTo(4);
        assertThat(output()).contains("RESULT: FAILED (local storage error (IOException); details in the log)")
                .doesNotContain("SYNTHETIC_PRIVATE_VALUE");
        output.reset();
        assertThat(run(d -> { throw new IllegalStateException("SYNTHETIC_PRIVATE_VALUE"); }, "test"))
                .isEqualTo(1);
        assertThat(output()).contains("RESULT: FAILED (unexpected local error (IllegalStateException); details in the log)")
                .doesNotContain("SYNTHETIC_PRIVATE_VALUE");
    }
}
