package mail.mcp.embedding;

import java.util.List;

/** One supported local ONNX embedding model: its inputs, output contract and file pins. */
public record ModelSpec(String id, String vectorVersion, int maxTokens, String queryPrefix, String passagePrefix,
                        String pooling, int cpuBatchSize, int cudaBatchSize, boolean builtIn,
                        String repository, String revision, List<PinnedFile> files) {
    public record PinnedFile(String remotePath, String localName, long size, String sha256) { }

    public ModelSpec {
        if (id == null || id.isBlank()) { throw new IllegalArgumentException("Model id is required"); }
        if (vectorVersion == null || vectorVersion.isBlank()) {
            throw new IllegalArgumentException("Model " + id + ": vectorVersion is required");
        }
        if (maxTokens < 1) { throw new IllegalArgumentException("Model " + id + ": maxTokens must be positive"); }
        if (queryPrefix == null || passagePrefix == null) {
            throw new IllegalArgumentException("Model " + id + ": prefixes cannot be null");
        }
        if (!"mean".equals(pooling) && !"cls".equals(pooling)) {
            throw new IllegalArgumentException("Model " + id + ": pooling must be mean or cls");
        }
        if (cpuBatchSize < 1 || cudaBatchSize < 1) {
            throw new IllegalArgumentException("Model " + id + ": batch sizes must be positive");
        }
        files = files == null ? List.of() : List.copyOf(files);
    }
}
