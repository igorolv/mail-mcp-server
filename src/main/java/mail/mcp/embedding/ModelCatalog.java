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

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final ModelSpec DEFAULT = loadBuiltIn(DEFAULT_MODEL);

    private static ModelSpec loadBuiltIn(String id) {
        try (var input = ModelCatalog.class.getResourceAsStream("/models/" + id + "/" + CONFIG_FILE)) {
            if (input == null) { throw new IllegalStateException("Missing built-in model descriptor: " + id); }
            return parse(JSON.readTree(input), id, true);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read built-in model descriptor: " + id, e);
        }
    }

    private ModelCatalog() { }

    public static ModelSpec defaultSpec() { return DEFAULT; }

    public static Optional<ModelSpec> findBuiltIn(String id) {
        return DEFAULT_MODEL.equals(id) ? Optional.of(DEFAULT) : Optional.empty();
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
        try {
            return parse(root, id, false);
        } catch (IllegalArgumentException e) {
            throw new ModelUnavailableException("Manual embedding model '" + id + "': invalid " + CONFIG_FILE
                    + ": " + e.getMessage(), e);
        }
    }

    // Only the packaged descriptor can supply the download location and file pins.
    private static ModelSpec parse(JsonNode root, String id, boolean builtIn) {
        if (root == null || !root.isObject()) { throw new IllegalArgumentException("Expected a JSON object"); }
        return new ModelSpec(id, requiredText(root, "vectorVersion"), positiveInt(root, "maxTokens", null),
                text(root, "queryPrefix", ""), text(root, "passagePrefix", ""), text(root, "pooling", "mean"),
                positiveInt(root, "cpuBatchSize", 1), positiveInt(root, "cudaBatchSize", 4), builtIn,
                builtIn ? requiredText(root, "repository") : null, builtIn ? requiredText(root, "revision") : null,
                builtIn ? List.of(JSON.convertValue(root.get("files"), ModelSpec.PinnedFile[].class)) : List.of());
    }

    private static String requiredText(JsonNode root, String name) {
        String value = text(root, name, "");
        if (value.isBlank()) { throw new IllegalArgumentException(name + " must be a nonblank string"); }
        return value;
    }

    private static String text(JsonNode root, String name, String fallback) {
        JsonNode node = root.get(name);
        if (node == null || node.isNull()) { return fallback; }
        if (!node.isString()) { throw new IllegalArgumentException(name + " must be a string"); }
        return node.asString();
    }

    private static int positiveInt(JsonNode root, String name, Integer fallback) {
        JsonNode node = root.get(name);
        if (node == null || node.isNull()) {
            if (fallback == null) { throw new IllegalArgumentException(name + " is required"); }
            return fallback;
        }
        if (!node.isIntegralNumber() || !node.canConvertToInt() || node.asInt() < 1) {
            throw new IllegalArgumentException(name + " must be a positive integer");
        }
        return node.asInt();
    }
}
