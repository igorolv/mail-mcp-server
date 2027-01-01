package mail.mcp;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class CliApplicationTest {
    @TempDir Path temp;

    @Test void usesExternalYamlWithoutStartingHttpOrLoadingConnectionsForHelp() throws Exception {
        Files.writeString(temp.resolve("broken.json"), "invalid JSON");
        try (var occupied = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            Files.writeString(temp.resolve("application.yml"), """
                    mail-mcp:
                      transport: http
                      connections-file: ${MAIL_MCP_DATA_DIR}/broken.json
                      embedding-model: none
                    server:
                      address: 127.0.0.1
                      port: %d
                    """.formatted(occupied.getLocalPort()));
            assertThat(run(0, "mail-reindex", "--help")).startsWith("Usage: ").doesNotContain("FAILED");
            assertThat(run(2, "mail-reprocess", "test")).contains("invalid connections configuration");
        }
    }

    @Test void analysisKeepsOptionLikeTextOutOfSpringAndStdoutFreeOfProtocolMessages() throws Exception {
        Files.writeString(temp.resolve("connections.json"), "invalid JSON");
        assertThat(run(0, "mail-analyze", "--example")).isEqualTo("example -> example (Snowball)\nRESULT: OK\n");
    }

    private String run(int code, String... args) throws Exception {
        var builder = McpStdioServerTest.applicationBuilder(temp);
        builder.command().addAll(List.of(args));
        var env = builder.environment();
        env.keySet().removeIf(k -> k.startsWith("MAIL_MCP_") || k.startsWith("SPRING_"));
        env.put("MAIL_MCP_DATA_DIR", temp.toString());
        env.put("SPRING_CONFIG_ADDITIONAL_LOCATION", temp.toUri().toString());
        var stdout = temp.resolve("stdout");
        var stderr = temp.resolve("stderr");
        Process process = builder.redirectOutput(stdout.toFile()).redirectError(stderr.toFile()).start();
        try {
            assertThat(process.waitFor(45, TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).as(Files.readString(stderr)).isEqualTo(code);
            return Files.readString(stdout).replace("\r\n", "\n");
        } finally {
            process.destroyForcibly();
        }
    }
}
