package mail.mcp.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;
import java.util.List;

/**
 * Current or last synchronization run, persisted by the writer-lock holder.
 * phase: the stage reached ({@code mail.mcp.sync.SyncPhase} id); null in status files written before phases.
 * progress: bounded counters within the current phase, or null when finished or not applicable.
 */
public record SyncStatus(String state, long pid, Instant startedAt, Instant finishedAt,
                         List<FolderProgress> folders, String error, boolean signInRejected,
                         String phase, PhaseProgress progress) {
    @JsonCreator
    public SyncStatus(@JsonProperty("state") String state, @JsonProperty("pid") long pid,
                      @JsonProperty("startedAt") Instant startedAt, @JsonProperty("finishedAt") Instant finishedAt,
                      @JsonProperty("folders") List<FolderProgress> folders, @JsonProperty("error") String error,
                      @JsonProperty("signInRejected") boolean signInRejected, @JsonProperty("phase") String phase,
                      @JsonProperty("progress") PhaseProgress progress) {
        this.state = state;
        this.pid = pid;
        this.startedAt = startedAt;
        this.finishedAt = finishedAt;
        this.folders = folders;
        this.error = error;
        this.signInRejected = signInRejected;
        this.phase = phase;
        this.progress = progress;
    }

    public SyncStatus(String state, long pid, Instant startedAt, Instant finishedAt,
                      List<FolderProgress> folders, String error, boolean signInRejected, String phase) {
        this(state, pid, startedAt, finishedAt, folders, error, signInRejected, phase, null);
    }
}
