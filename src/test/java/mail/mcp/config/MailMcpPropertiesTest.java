package mail.mcp.config;

import mail.mcp.TestSettings;
import mail.mcp.embedding.EmbeddingService;
import mail.mcp.embedding.ModelCatalog;
import mail.mcp.embedding.ModelUnavailableException;
import mail.mcp.embedding.OnnxDevice;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MailMcpPropertiesTest {
    @TempDir Path temp;

    private MailMcpProperties bind(String key, String value) {
        return TestSettings.bind(Map.of(key, value));
    }

    @Test void redactionSetting() {
        assertThat(TestSettings.DEFAULTS.redactSecrets()).isFalse();
        assertThat(bind("redact-secrets", "true").redactSecrets()).isTrue();
        assertThat(bind("redact-secrets", "false").redactSecrets()).isFalse();
        assertThatThrownBy(() -> bind("redact-secrets", "invalid"))
                .isInstanceOf(org.springframework.boot.context.properties.bind.BindException.class);
    }

    @Test void vectorsEnabledByDefault() throws Exception {
        try (var yaml = getClass().getClassLoader().getResourceAsStream("application.yml")) {
            assertThat(new String(yaml.readAllBytes(), StandardCharsets.UTF_8))
                    .contains("embedding-model: ${MAIL_MCP_EMBEDDING_MODEL:user2-small}")
                    .contains("onnx-device: ${MAIL_MCP_ONNX_DEVICE:auto}");
        }

        var defaultService = TestSettings.properties(temp.toString(), null).embeddingService();
        assertThat(defaultService.enabled()).isTrue();
        assertThat(defaultService.modelId()).isEqualTo(ModelCatalog.DEFAULT_MODEL);
        assertThat(defaultService.device().mode()).isEqualTo(OnnxDevice.Mode.AUTO);
        assertThat(defaultService.spec().maxTokens()).isEqualTo(4096);
        assertThat(defaultService.spec().cpuBatchSize()).isEqualTo(1);
        assertThat(defaultService.spec().cudaBatchSize()).isEqualTo(4);
        assertThat(defaultService.spec().vectorVersion()).isEqualTo("user2-small-v1");
        assertThat(temp.resolve("models")).doesNotExist();

        var custom = TestSettings.properties(temp.toString(), "my_model-2.0", "cuda:1");
        assertThat(custom.embeddingModel()).isEqualTo("my_model-2.0");
        assertThat(custom.onnxDevice()).isEqualTo("cuda:1");
        try (var service = custom.embeddingService()) {
            assertThat(service.enabled()).isTrue();
            assertThat(service.modelId()).isEqualTo("my_model-2.0");
            assertThat(service.device()).isEqualTo(new OnnxDevice(OnnxDevice.Mode.CUDA, 1));
        }
        for (String builtIn : new String[] {"user2-small", "e5-small", "custom_1"}) {
            assertThat(bind("embedding-model", builtIn).embeddingModel()).isEqualTo(builtIn);
        }
        for (String invalid : new String[] {"", " ", "../model", "a/b", "a\\b", "..", ".", "bad id", "bad:id", "a..b", "-x"}) {
            assertThatThrownBy(() -> bind("embedding-model", invalid).embeddingService())
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("embedding model");
            assertThatThrownBy(() -> new EmbeddingService(temp, invalid, "cpu", TestSettings.modelFiles(),
                    (dir, spec, device, nativeCache) -> { throw new AssertionError("must not load"); }))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        for (String invalid : new String[] {"", " ", "gpu", "cuda:-1", "cuda:x", "cuda:1:2"}) {
            assertThatThrownBy(() -> bind("onnx-device", invalid).embeddingService())
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("ONNX device");
        }

        try (var disabled = TestSettings.properties(temp.toString(), "none", "auto").embeddingService()) {
            assertThat(disabled.enabled()).isFalse();
            assertThat(disabled.modelId()).isNull();
            disabled.prepareIndexing();
            assertThat(disabled.newIndexingRun().embed(null, java.util.List.of())).isNull();
            assertThatThrownBy(() -> disabled.queryVector("anything")).isInstanceOf(ModelUnavailableException.class);
            assertThat(temp.resolve("models")).doesNotExist();
            assertThat(disabled.newIndexingRun().stats().embedded()).isZero();
        }
        assertThat(Files.exists(temp.resolve("models"))).isFalse();
        assertThat(System.getProperty("DJL_CACHE_DIR")).isNull();
    }

    @Test void bindsProcessingSettingsAndRejectsInvalidLimits() {
        var settings = TestSettings.bind(Map.of(
                "sync.max-message-size", "8MB", "sync.imap-fetch-size", "32KB",
                "model-download.connect-timeout", "6s", "model-download.request-timeout", "2m",
                "chunking.max-chars", "512", "indexing.commit-interval", "3",
                "conversion.max-attachment-size", "4MB", "conversion.max-xlsx-size", "1MB",
                "conversion.pandoc-executable", "missing-synthetic-pandoc"));
        assertThat(settings.sync().maxMessageSize().toBytes()).isEqualTo(8L << 20);
        assertThat(settings.sync().imapFetchSize().toBytes()).isEqualTo(32L << 10);
        assertThat(settings.modelDownload().connectTimeout()).hasSeconds(6);
        assertThat(settings.modelDownload().requestTimeout()).hasMinutes(2);
        var config = new SyncConfig();
        var options = config.indexingOptions(settings);
        assertThat(options.maxChars()).isEqualTo(512);
        assertThat(options.commitDue(2)).isFalse();
        assertThat(options.commitDue(3)).isTrue();
        assertThat(options.maxAttachmentBytes()).isEqualTo(4L << 20);
        assertThat(options.maxXlsxBytes()).isEqualTo(1L << 20);
        assertThatThrownBy(config.pandocLocator(settings)::get).isInstanceOf(mail.mcp.convert.PandocException.class);
        for (String key : List.of("search.vector-candidates", "search.branch-groups", "search.fused-groups",
                "search.semantic-snippet-chars", "chunking.max-chars", "indexing.commit-interval",
                "sync.max-message-size", "sync.imap-fetch-size", "conversion.max-xlsx-size",
                "conversion.max-attachment-size", "model-download.connect-timeout", "model-download.request-timeout")) {
            assertThatThrownBy(() -> bind(key, "0")).as(key).hasRootCauseInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> bind("search.rrf-k", "-1")).hasRootCauseInstanceOf(IllegalArgumentException.class);
    }
}
