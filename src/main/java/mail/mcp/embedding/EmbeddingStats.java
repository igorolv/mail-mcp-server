package mail.mcp.embedding;

/** Chunk counts of one indexing run. */
public record EmbeddingStats(int embedded, int truncated) {
    public static final EmbeddingStats ZERO = new EmbeddingStats(0, 0);
}
