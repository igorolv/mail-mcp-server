package mail.mcp.config;

import mail.mcp.embedding.EmbeddingService;
import mail.mcp.embedding.ModelCatalog;
import mail.mcp.embedding.ModelUnavailableException;
import mail.mcp.embedding.OnnxDevice;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MailMcpPropertiesTest {
    @TempDir Path temp;

    private MailMcpProperties bind(String key, String value) {
        return new Binder(new MapConfigurationPropertySource(Map.of("mail-mcp." + key, value)))
                .bind("mail-mcp", MailMcpProperties.class).get();
    }

    @Test void redactionSetting() {
        assertThat(new MailMcpProperties(null, null).redactSecrets()).isFalse();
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

        var defaultService = new MailMcpProperties(temp.toString(), null).embeddingService();
        assertThat(defaultService.enabled()).isTrue();
        assertThat(defaultService.modelId()).isEqualTo(ModelCatalog.DEFAULT_MODEL);
        assertThat(defaultService.device().mode()).isEqualTo(OnnxDevice.Mode.AUTO);
        assertThat(defaultService.spec().maxTokens()).isEqualTo(4096);
        assertThat(defaultService.spec().cpuBatchSize()).isEqualTo(1);
        assertThat(defaultService.spec().cudaBatchSize()).isEqualTo(4);
        assertThat(defaultService.spec().vectorVersion()).isEqualTo("user2-small-v1");
        assertThat(temp.resolve("models")).doesNotExist();

        var custom = new Binder(new MapConfigurationPropertySource(Map.of(
                "mail-mcp.embedding-model", "my_model-2.0", "mail-mcp.onnx-device", "cuda:1")))
                .bind("mail-mcp", MailMcpProperties.class).get();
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
            assertThatThrownBy(() -> new EmbeddingService(temp, invalid, "cpu", new mail.mcp.embedding.ModelFiles(),
                    (dir, spec, device, nativeCache) -> { throw new AssertionError("must not load"); }))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        for (String invalid : new String[] {"", " ", "gpu", "cuda:-1", "cuda:x", "cuda:1:2"}) {
            assertThatThrownBy(() -> bind("onnx-device", invalid).embeddingService())
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("ONNX device");
        }

        try (var disabled = new MailMcpProperties(temp.toString(), null, false, "none", "auto").embeddingService()) {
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
}
