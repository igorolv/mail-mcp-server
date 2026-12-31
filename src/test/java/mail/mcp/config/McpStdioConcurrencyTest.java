package mail.mcp.config;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.modern.McpSchema;
import io.modelcontextprotocol.modern.server.McpServer;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import io.modelcontextprotocol.modern.server.feature.McpSyncTool;
import io.modelcontextprotocol.modern.server.feature.ToolsFeature;
import io.modelcontextprotocol.modern.server.transport.StdioMcpTransport;
import org.springframework.ai.mcp.modern.InMemorySyncToolRepository;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Concurrent stdio regression test for MCP Java SDK #686. Adapted from jdbc-mcp-server
 * {@code config/McpStdioConcurrencyTest} @ {@code c2c4362}.
 */
class McpStdioConcurrencyTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void simultaneousToolCompletionsDeliverEveryResponse() throws Exception {
        int calls = 24;
        // Two overlapping handlers prove concurrency. Waiting for the entire batch can
        // exhaust the shared scheduler before the remaining requests reach the handler.
        CountDownLatch twoStarted = new CountDownLatch(2);
        CountDownLatch releaseAll = new CountDownLatch(1);

        try (PipedInputStream serverInput = new PipedInputStream();
             PipedOutputStream clientOutput = new PipedOutputStream(serverInput);
             LineOutputStream serverOutput = new LineOutputStream();
             BufferedWriter requests = new BufferedWriter(new OutputStreamWriter(clientOutput, StandardCharsets.UTF_8))) {

            var definition = McpSchema.Tool.builder("concurrent", Map.of("type", "object", "properties", Map.of()))
                    .build();
            var tool = McpSyncTool.of(definition, (context, request) -> {
                twoStarted.countDown();
                try {
                    if (!releaseAll.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("tool calls were not released");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
                return McpSyncResponse.result(McpSchema.CallToolResult.builder()
                        .content(List.of(McpSchema.TextContent.builder("done").build())).build());
            });
            var repository = InMemorySyncToolRepository.builder().tools(List.of(tool)).build();
            var server = McpServer.builder()
                    .serverInfo(McpSchema.Implementation.builder("concurrency-test", "1").build())
                    .feature(ToolsFeature.ofSync(repository)).build();
            var transport = new StdioMcpTransport(server, McpJsonDefaults.getMapper(), serverInput, serverOutput);
            var serving = transport.start().subscribe();
            try {
                for (int id = 2; id < calls + 2; id++) {
                    send(requests, "{\"jsonrpc\":\"2.0\",\"id\":" + id +
                            ",\"method\":\"tools/call\",\"params\":{\"name\":\"concurrent\",\"arguments\":{}," +
                            "\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\"," +
                            "\"io.modelcontextprotocol/clientCapabilities\":{}}}}");
                }
                assertThat(twoStarted.await(10, TimeUnit.SECONDS)).as("two concurrent tool calls").isTrue();
                releaseAll.countDown();

                Set<Integer> receivedIds = new HashSet<>();
                for (int i = 0; i < calls; i++) {
                    JsonNode response = JSON.readTree(serverOutput.readLine());
                    assertThat(response.get("error")).isNull();
                    assertThat(response.get("result").toString()).contains("done");
                    assertThat(receivedIds.add(response.get("id").asInt())).isTrue();
                }
                assertThat(receivedIds).containsExactlyInAnyOrderElementsOf(
                        java.util.stream.IntStream.range(2, calls + 2).boxed().toList());
            } finally {
                releaseAll.countDown();
                transport.closeGracefully().block(java.time.Duration.ofSeconds(5));
                serving.dispose();
            }
        }
    }

    private static final class LineOutputStream extends OutputStream {
        private final ByteArrayOutputStream currentLine = new ByteArrayOutputStream();
        private final BlockingQueue<String> lines = new LinkedBlockingQueue<>();

        @Override
        public synchronized void write(int value) {
            if (value == '\n') {
                lines.add(currentLine.toString(StandardCharsets.UTF_8));
                currentLine.reset();
            } else {
                currentLine.write(value);
            }
        }

        String readLine() throws InterruptedException {
            String line = lines.poll(3, TimeUnit.SECONDS);
            assertThat(line).as("stdio response").isNotNull();
            return line;
        }
    }

    private static void send(BufferedWriter requests, String message) throws Exception {
        requests.write(message);
        requests.newLine();
        requests.flush();
    }
}
