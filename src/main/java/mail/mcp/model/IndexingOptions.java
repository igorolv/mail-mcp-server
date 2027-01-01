package mail.mcp.model;

/** Settings shared by incremental sync and both local indexing commands. */
public record IndexingOptions(int maxChars, int commitInterval, long maxAttachmentBytes, long maxXlsxBytes) {
    public boolean commitDue(int processed) { return processed % commitInterval == 0; }
}
