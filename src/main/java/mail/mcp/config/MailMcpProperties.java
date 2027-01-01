package mail.mcp.config;

import mail.mcp.embedding.EmbeddingService;
import mail.mcp.embedding.ModelCatalog;
import mail.mcp.embedding.OnnxDevice;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.function.UnaryOperator;

/**
 * Top-level server settings: where local data lives, where the connections file is and which
 * optional local embedding model/device to use.
 *
 * <p>Modeled on jdbc-mcp-server {@code config/JdbcMcpProperties} @ {@code c2c4362}.
 *
 * @param dataDir         root of all local data; {@code ~/.mail-mcp-server} when blank. Each
 *                        connection gets {@code <data-dir>/<connection>/}, logs go to
 *                        {@code <data-dir>/logs/}
 * @param connectionsFile JSON file with the named mailboxes; {@code <data-dir>/connections.json}
 *                        when blank
 * @param redactSecrets   optional tool-output secret replacement; never changes local data
 * @param embeddingModel  {@code user2-small} when omitted, {@code none}, or a manual local model id
 * @param onnxDevice      {@code auto} (default), {@code cpu}, {@code cuda} or {@code cuda:<id>}
 */
@ConfigurationProperties(prefix = "mail-mcp")
public record MailMcpProperties(String dataDir, String connectionsFile, boolean redactSecrets,
                                String embeddingModel, String onnxDevice) {

    @ConstructorBinding
    public MailMcpProperties { }

    public MailMcpProperties(String dataDir, String connectionsFile, boolean redactSecrets) {
        this(dataDir, connectionsFile, redactSecrets, ModelCatalog.DEFAULT_MODEL, OnnxDevice.DEFAULT_SPEC);
    }

    public MailMcpProperties(String dataDir, String connectionsFile) {
        this(dataDir, connectionsFile, false, ModelCatalog.DEFAULT_MODEL, OnnxDevice.DEFAULT_SPEC);
    }

    /** Environment variable that overrides {@link #dataDir()}. */
    public static final String DATA_DIR_ENV = "MAIL_MCP_DATA_DIR";

    /** Environment variable that overrides {@link #connectionsFile()}. */
    public static final String CONNECTIONS_FILE_ENV = "MAIL_MCP_CONNECTIONS_FILE";

    public static final String REDACT_SECRETS_ENV = "MAIL_MCP_REDACT_SECRETS";

    public static final String EMBEDDING_MODEL_ENV = "MAIL_MCP_EMBEDDING_MODEL";

    public static final String ONNX_DEVICE_ENV = "MAIL_MCP_ONNX_DEVICE";

    /**
     * Settings read straight from the environment, for user-run commands without Spring.
     * Mirrors the {@code mail-mcp.*} block of {@code application.yml}.
     */
    public static MailMcpProperties fromEnvironment(UnaryOperator<String> env) {
        String redaction = env.apply(REDACT_SECRETS_ENV);
        if (redaction != null && !redaction.equalsIgnoreCase("true") && !redaction.equalsIgnoreCase("false")) {
            throw new IllegalArgumentException("MAIL_MCP_REDACT_SECRETS must be true or false");
        }
        String model = ModelCatalog.selection(env.apply(EMBEDDING_MODEL_ENV));
        String device = env.apply(ONNX_DEVICE_ENV);
        if (device == null) { device = OnnxDevice.DEFAULT_SPEC; }
        else { OnnxDevice.parse(device); }
        return new MailMcpProperties(env.apply(DATA_DIR_ENV), env.apply(CONNECTIONS_FILE_ENV),
                Boolean.parseBoolean(redaction), model, device);
    }

    public Path resolvedDataDir() {
        String dir = dataDir;
        if (dir == null || dir.isBlank()) {
            dir = System.getProperty("user.home", ".") + "/.mail-mcp-server";
        }
        return Paths.get(expandHome(dir.trim())).normalize();
    }

    /** Path of the connections file: the configured one, or {@code <data-dir>/connections.json}. */
    public Path resolvedConnectionsFile() {
        if (connectionsFile == null || connectionsFile.isBlank()) {
            return resolvedDataDir().resolve("connections.json");
        }
        return Paths.get(expandHome(connectionsFile.trim())).normalize();
    }

    /** Local data of one connection: {@code <data-dir>/<connection>}. */
    public Path connectionDir(String connection) {
        return resolvedDataDir().resolve(connection);
    }

    /** The process-wide embedding service selected by these settings; loads lazily on first use. */
    public EmbeddingService embeddingService() {
        return new EmbeddingService(resolvedDataDir(), embeddingModel(), onnxDevice());
    }

    /** Test seam with an explicit backend loader. */
    public EmbeddingService embeddingService(EmbeddingService.BackendLoader loader) {
        return new EmbeddingService(resolvedDataDir(), embeddingModel(), onnxDevice(), loader);
    }

    private static String expandHome(String path) {
        return path.startsWith("~") ? System.getProperty("user.home", ".") + path.substring(1) : path;
    }
}
