package mail.mcp.embedding;

import java.io.IOException;
import java.util.List;

/** In-process embedding backend of one loaded model. */
public interface EmbeddingBackend extends AutoCloseable {
    /** Vectors in input order, plus whether each input exceeded the model token limit. */
    record Batch(float[][] vectors, boolean[] truncated) { }

    Batch embed(List<String> texts) throws IOException;

    /** True when this session was opened on CUDA rather than CPU. */
    boolean cuda();

    /** Known output dimension, or 0 when it is discovered from the first batch. */
    default int dimension() { return 0; }

    @Override void close();
}
