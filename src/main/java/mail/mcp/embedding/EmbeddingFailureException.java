package mail.mcp.embedding;

/** One message could not be embedded; its chunks are published without vectors. */
public class EmbeddingFailureException extends RuntimeException {
    public EmbeddingFailureException(String message) { super(message); }

    public EmbeddingFailureException(String message, Throwable cause) { super(message, cause); }
}
