package mail.mcp.config;

import mail.mcp.embedding.EmbeddingService;
import mail.mcp.embedding.ModelFiles;
import mail.mcp.embedding.OnnxEmbeddingModel;
import mail.mcp.index.HybridSearchOptions;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.unit.DataSize;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;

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
                                String embeddingModel, String onnxDevice, HybridSearchOptions search,
                                Chunking chunking, Indexing indexing, Sync sync, Conversion conversion,
                                ModelDownload modelDownload) {

    public record Chunking(int maxChars) {
        public Chunking {
            if (maxChars < 2) { throw new IllegalArgumentException("chunking.max-chars must be at least 2"); }
        }
    }

    public record Indexing(int commitInterval) {
        public Indexing {
            if (commitInterval < 1) { throw new IllegalArgumentException("indexing.commit-interval must be positive"); }
        }
    }

    public record Sync(DataSize maxMessageSize, DataSize imapFetchSize) {
        public Sync {
            if (maxMessageSize.toBytes() < 1 || imapFetchSize.toBytes() < 1
                    || imapFetchSize.toBytes() > Integer.MAX_VALUE) {
                throw new IllegalArgumentException("Sync sizes must be positive and imap-fetch-size must fit an int");
            }
        }
    }

    public record Conversion(String pandocExecutable, DataSize maxAttachmentSize, DataSize maxXlsxSize) {
        public Conversion {
            if (pandocExecutable.isBlank() || maxAttachmentSize.toBytes() < 1 || maxXlsxSize.toBytes() < 1) {
                throw new IllegalArgumentException("Conversion requires a Pandoc executable and positive file sizes");
            }
        }
    }

    public record ModelDownload(Duration connectTimeout, Duration requestTimeout) {
        public ModelDownload {
            if (!connectTimeout.isPositive() || !requestTimeout.isPositive()) {
                throw new IllegalArgumentException("Model download timeouts must be positive");
            }
        }
    }

    public static final String CONNECTIONS_FILE_ENV = "MAIL_MCP_CONNECTIONS_FILE";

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
        return embeddingService(OnnxEmbeddingModel::open);
    }

    /** Test seam with an explicit backend loader. */
    public EmbeddingService embeddingService(EmbeddingService.BackendLoader loader) {
        return new EmbeddingService(resolvedDataDir(), embeddingModel, onnxDevice,
                new ModelFiles(modelDownload.connectTimeout(), modelDownload.requestTimeout()), loader);
    }

    private static String expandHome(String path) {
        return path.startsWith("~") ? System.getProperty("user.home", ".") + path.substring(1) : path;
    }
}
