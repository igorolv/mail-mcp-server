package mail.mcp.embedding;

/** The selected embedding model or its files cannot be used; indexing and hybrid search stop. */
public class ModelUnavailableException extends IllegalStateException {
    public ModelUnavailableException(String message) { super(message); }

    public ModelUnavailableException(String message, Throwable cause) { super(message, cause); }
}
