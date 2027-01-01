package mail.mcp.tools;

import mail.mcp.TestSettings;
import mail.mcp.config.JsonConfig;
import mail.mcp.connections.AuthKind;
import mail.mcp.connections.ConnectionDefinition;
import mail.mcp.connections.ConnectionRegistry;
import mail.mcp.connections.ConnectionType;
import mail.mcp.index.MailIndex;
import mail.mcp.model.FolderProgress;
import mail.mcp.model.SyncStatus;
import mail.mcp.store.MessageStore;
import mail.mcp.sync.SyncService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class SyncToolsTest {
    @TempDir Path dir;

    private SyncTools tools() {
        var mapper = new JsonConfig().mailMcpObjectMapper();
        var registry = new ConnectionRegistry(List.of(new ConnectionDefinition("local", null,
                ConnectionType.IMAP, AuthKind.APP_PASSWORD, null, null, dir, null)),
                d -> { throw new AssertionError("no source"); });
        return new SyncTools(registry, new SyncService(registry,
                () -> { throw new AssertionError("no pandoc"); }, mapper, TestSettings.disabled(), TestSettings.INDEXING), mapper);
    }

    @Test void syncStatusIsNeverWithoutAFile() {
        var result = tools().syncStatus("local");
        assertThat(result.state()).isEqualTo("never");
        assertThat(result.phase()).isNull();
        assertThat(result.folders()).isEmpty();
        assertThat(result.downloaded()).isZero();
        assertThat(result.signInRejected()).isFalse();
    }

    @Test void syncStatusReportsInterruptedForADeadPid() throws Exception {
        Process child = new ProcessBuilder(ProcessHandle.current().info().command().orElseThrow(), "-version")
                .redirectError(ProcessBuilder.Redirect.DISCARD).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        child.waitFor();
        var store = new MessageStore(dir, new JsonConfig().mailMcpObjectMapper());
        store.writeSyncStatus(new SyncStatus("running", child.pid(), Instant.now(), null,
                List.of(new FolderProgress("INBOX", 2, 1, 3, false, true)), null, false, "downloading"));
        var result = tools().syncStatus("local");
        assertThat(result.state()).isEqualTo("interrupted");
        assertThat(result.phase()).isEqualTo("downloading");
        assertThat(result.downloaded()).isEqualTo(2);
        assertThat(result.failed()).isEqualTo(1);
        assertThat(result.removed()).isEqualTo(3);
        assertThat(store.readSyncStatus().orElseThrow().state()).isEqualTo("running");
    }

    @Test void syncStatusReportsInterruptedForThisProcessWithoutARun() {
        var store = new MessageStore(dir, new JsonConfig().mailMcpObjectMapper());
        store.writeSyncStatus(new SyncStatus("running", ProcessHandle.current().pid(), Instant.now(), null,
                List.of(), null, false, "downloading"));
        assertThat(tools().syncStatus("local").state()).isEqualTo("interrupted");
    }

    @Test void syncStatusChecksTheWriteLockOfAnotherLiveProcess() {
        long otherLivePid = ProcessHandle.current().parent().orElseThrow().pid();
        var store = new MessageStore(dir, new JsonConfig().mailMcpObjectMapper());
        store.writeSyncStatus(new SyncStatus("running", otherLivePid, Instant.now(), null,
                List.of(), null, false, "downloading"));
        try (var writer = MailIndex.openWriter(dir)) {
            assertThat(tools().syncStatus("local").state()).isEqualTo("running");
        }
        assertThat(tools().syncStatus("local").state()).isEqualTo("interrupted");
        try (var writer = MailIndex.openWriter(dir)) {
            assertThat(writer).isNotNull(); // the probe released the lock
        }
    }
    @Test void syncStatusExposesRescannedSeparatelyFromReset() {
        var store = new MessageStore(dir, new JsonConfig().mailMcpObjectMapper());
        store.writeSyncStatus(new SyncStatus("completed", 1, Instant.now(), Instant.now(), List.of(
                new FolderProgress("ews", 1, 0, 0, false, true, true),
                new FolderProgress("imap", 2, 0, 1, true, true, false)), null, false, "downloading"));
        var folders = tools().syncStatus("local").folders();
        assertThat(folders.get(0).rescanned()).isTrue();
        assertThat(folders.get(0).reset()).isFalse();
        assertThat(folders.get(1).rescanned()).isFalse();
        assertThat(folders.get(1).reset()).isTrue();
    }

    @Test void syncStatusExposesPhaseProgressAndReadsLegacyFilesWithoutIt() throws Exception {
        var store = new MessageStore(dir, new JsonConfig().mailMcpObjectMapper());
        store.writeSyncStatus(new SyncStatus("running", ProcessHandle.current().pid(), Instant.now(), null,
                List.of(), null, false, "checkingLocal",
                new mail.mcp.model.PhaseProgress(1_200, 27_456, "messages")));
        var result = tools().syncStatus("local");
        assertThat(result.phase()).isEqualTo("checkingLocal");
        assertThat(result.progress()).isEqualTo(new mail.mcp.api.PhaseProgressInfo(1_200, 27_456, "messages"));

        java.nio.file.Files.writeString(dir.resolve(MessageStore.SYNC_STATUS_FILE), """
                {"state":"completed","pid":1,"startedAt":"2026-10-31T00:00:00Z",
                "finishedAt":"2026-10-31T00:01:00Z","folders":[],"error":null,
                "signInRejected":false,"phase":"downloading"}
                """);
        var legacy = tools().syncStatus("local");
        assertThat(legacy.state()).isEqualTo("completed");
        assertThat(legacy.phase()).isEqualTo("downloading");
        assertThat(legacy.progress()).isNull();
    }

}
