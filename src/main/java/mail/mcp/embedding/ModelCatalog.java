package mail.mcp.embedding;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

/**
 * The approved built-in catalog and the manual local model format (docs/research/RT-14-local-embedding-models.md).
 * Adding a built-in model is a new catalog entry; every other valid single-segment id names a
 * manually installed directory under {@code <data-dir>/models/<id>/}.
 */
public final class ModelCatalog {
    public static final String HUGGING_FACE = "https://huggingface.co";
    public static final String DEFAULT_MODEL = "user2-small";
    public static final String NONE = "none";
    public static final String MODEL_FILE = "model.onnx";
    public static final String TOKENIZER_FILE = "tokenizer.json";
    public static final String CONFIG_FILE = "model.json";

    public static final List<ModelSpec> BUILT_IN = List.of(new ModelSpec(
            "user2-small", "user2-small-v1", 4096, "search_query: ", "search_document: ", "mean", 1, 4, true,
            "Pood666/USER2-small", "d89a03d851150c462f6db888b81d3b8d9aa0e7f3",
            List.of(new ModelSpec.PinnedFile("onnx/model.onnx", "model.onnx", 137_879_514L,
                            "274d7e4476fd8a99acf208315eae78e2b3b4524264efb40d14beb3618daaa29a"),
                    new ModelSpec.PinnedFile("onnx/tokenizer.json", "tokenizer.json", 4_753_524L,
                            "8bdc337bdee65a5fdb697df1ac7453b2ae5c34c105125eac5f68c87827395c4e"))));

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private ModelCatalog() { }

    public static ModelSpec defaultSpec() { return BUILT_IN.getFirst(); }

    public static Optional<ModelSpec> findBuiltIn(String id) {
        return BUILT_IN.stream().filter(spec -> spec.id().equals(id)).findFirst();
    }

    /**
     * @return {@link #NONE} or a validated selected model id; {@code null} means the built-in default
     * @throws IllegalArgumentException for blank values, path separators, {@code ..} or invalid characters
     */
    public static String selection(String raw) {
        if (raw == null) { return DEFAULT_MODEL; }
        if (raw.equals(NONE)) { return NONE; }
        validateId(raw);
        return raw;
    }

    public static void validateId(String id) {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("Invalid embedding model id: MAIL_MCP_EMBEDDING_MODEL must not be blank; "
                    + "use a model id or none");
        }
        if (!id.matches("[A-Za-z0-9][A-Za-z0-9._-]*") || id.contains("..")) {
            throw new IllegalArgumentException("Invalid embedding model id '" + id
                    + "': use a single directory name of letters, digits, '.', '_' or '-'");
        }
    }

    /** Reads and validates {@code model.json} of a manually installed model; never downloads. */
    public static ModelSpec readCustomSpec(Path modelDir, String id) {
        validateId(id);
        if (NONE.equals(id) || findBuiltIn(id).isPresent()) {
            throw new IllegalArgumentException("Not a manual local model id: " + id);
        }
        Path config = modelDir.resolve(CONFIG_FILE);
        if (!Files.isRegularFile(config)) {
            throw new ModelUnavailableException("Manual embedding model '" + id + "' has no " + CONFIG_FILE
                    + " in " + modelDir);
        }
        final JsonNode root;
        try {
            root = JSON.readTree(Files.readString(config));
        } catch (IOException | RuntimeException e) {
            throw new ModelUnavailableException("Manual embedding model '" + id + "': cannot read "
                    + CONFIG_FILE + ": " + e.getMessage(), e);
        }
        if (root == null || !root.isObject()) {
            throw new ModelUnavailableException("Manual embedding model '" + id + "': " + CONFIG_FILE
                    + " must be a JSON object");
        }
        try {
            String version = requiredText(root, "vectorVersion");
            int maxTokens = item(root, "maxTokens", true).asInt();
            if (maxTokens < 1) { throw new IllegalArgumentException("maxTokens must be a positive integer"); }
            String queryPrefix = optionalText(root, "queryPrefix", "");
            String passagePrefix = optionalText(root, "passagePrefix", "");
            String pooling = optionalText(root, "pooling", "mean");
            if (!pooling.equals("mean") && !pooling.equals("cls")) {
                throw new IllegalArgumentException("pooling must be \"mean\" or \"cls\"");
            }
            int cpuBatch = optionalPositiveInt(root, "cpuBatchSize", 1);
            int cudaBatch = optionalPositiveInt(root, "cudaBatchSize", 4);
            return new ModelSpec(id, version, maxTokens, queryPrefix, passagePrefix, pooling,
                    cpuBatch, cudaBatch, false, null, null, List.of());
        } catch (IllegalArgumentException e) {
            throw new ModelUnavailableException("Manual embedding model '" + id + "': invalid " + CONFIG_FILE
                    + ": " + e.getMessage(), e);
        }
    }

    private static String requiredText(JsonNode root, String name) {
        JsonNode node = item(root, name, true);
        if (!node.isString() || node.asString().isBlank()) {
            throw new IllegalArgumentException(name + " must be a nonblank string");
        }
        return node.asString();
    }

    private static String optionalText(JsonNode root, String name, String fallback) {
        if (root == null || !root.has(name) || root.get(name).isNull()) { return fallback; }
        JsonNode node = item(root, name, false);
        if (!node.isString()) { throw new IllegalArgumentException(name + " must be a string"); }
        return node.asString();
    }

    private static int optionalPositiveInt(JsonNode root, String name, int fallback) {
        if (!root.has(name) || root.get(name).isNull()) { return fallback; }
        JsonNode node = item(root, name, false);
        if (!node.isIntegralNumber()) { throw new IllegalArgumentException(name + " must be a positive integer"); }
        int value = node.asInt();
        if (value < 1) { throw new IllegalArgumentException(name + " must be a positive integer"); }
        return value;
    }

    private static JsonNode item(JsonNode root, String name, boolean required) {
        if (!root.has(name)) {
            if (required) { throw new IllegalArgumentException(name + " is required"); }
            return null;
        }
        JsonNode node = root.get(name);
        if (node.isNull() && !required) { return null; }
        return node;
    }
}
