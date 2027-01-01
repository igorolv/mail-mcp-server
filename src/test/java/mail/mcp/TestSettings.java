package mail.mcp;

import mail.mcp.config.MailMcpProperties;
import mail.mcp.config.SyncConfig;
import mail.mcp.embedding.EmbeddingService;
import mail.mcp.embedding.ModelFiles;
import mail.mcp.model.IndexingOptions;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mock.env.MockEnvironment;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Map;

/** Bind the packaged defaults without inheriting the developer's environment. */
public final class TestSettings {
    private static final PropertySource<?> YAML = yaml();
    public static final MailMcpProperties DEFAULTS = bind(Map.of());
    public static final IndexingOptions INDEXING = new SyncConfig().indexingOptions(DEFAULTS);
    public static final int CHUNK_SIZE = INDEXING.maxChars();
    public static final long MAX_MIME = DEFAULTS.sync().maxMessageSize().toBytes();
    public static final int FETCH_SIZE = Math.toIntExact(DEFAULTS.sync().imapFetchSize().toBytes());

    public static ModelFiles modelFiles() {
        var timeouts = DEFAULTS.modelDownload();
        return new ModelFiles(timeouts.connectTimeout(), timeouts.requestTimeout());
    }

    public static EmbeddingService disabled() {
        return properties(".", "none", "auto").embeddingService();
    }

    private static PropertySource<?> yaml() {
        try {
            return new YamlPropertySourceLoader().load("defaults", new ClassPathResource("application.yml")).getFirst();
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }

    public static MailMcpProperties bind(Map<String, String> overrides) {
        var env = new MockEnvironment().withProperty("user.home", ".");
        env.getPropertySources().addLast(YAML);
        overrides.forEach((key, value) -> env.setProperty("mail-mcp." + key, value));
        return Binder.get(env).bind("mail-mcp", MailMcpProperties.class).get();
    }

    public static MailMcpProperties properties(String dir, String file) {
        return bind(Map.of("data-dir", dir, "connections-file", file == null ? "" : file));
    }

    public static MailMcpProperties properties(String dir, String model, String device) {
        return bind(Map.of("data-dir", dir, "embedding-model", model, "onnx-device", device));
    }
}
