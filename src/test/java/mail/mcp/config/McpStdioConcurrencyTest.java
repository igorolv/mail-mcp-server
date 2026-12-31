package mail.mcp.config;

import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpSyncServer;
import io.modelcontextprotocol.server.transport.StdioServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema;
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
        int calls = Math.min(24, reactor.core.scheduler.Schedulers.DEFAULT_BOUNDED_ELASTIC_SIZE);
        CountDownLatch allStarted = new CountDownLatch(calls);
        CountDownLatch releaseAll = new CountDownLatch(1);

        try (PipedInputStream serverInput = new PipedInputStream();
             PipedOutputStream clientOutput = new PipedOutputStream(serverInput);
             LineOutputStream serverOutput = new LineOutputStream();
             BufferedWriter requests = new BufferedWriter(new OutputStreamWriter(clientOutput, StandardCharsets.UTF_8))) {

            StdioServerTransportProvider transport = new StdioServerTransportProvider(
                    McpJsonDefaults.getMapper(), serverInput, serverOutput);
            McpSchema.Tool tool = McpSchema.Tool.builder("concurrent", Map.of("type", "object", "properties", Map.of()))
                    .build();
            McpSyncServer server = McpServer.sync(transport)
                    .serverInfo("concurrency-test", "1")
                    .toolCall(tool, (exchange, request) -> {
                        allStarted.countDown();
                        try {
                            if (!releaseAll.await(10, TimeUnit.SECONDS)) {
                                throw new IllegalStateException("tool calls were not released");
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(e);
                        }
                        return McpSchema.CallToolResult.builder().addTextContent("done").build();
                    })
                    .build();

            try {
                send(requests, "{" +
                        "\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"," +
                        "\"params\":{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{}," +
                        "\"clientInfo\":{\"name\":\"test\",\"version\":\"1\"}}}");
                assertThat(serverOutput.readLine()).contains("\"id\":1");
                send(requests, "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}");

                for (int id = 2; id < calls + 2; id++) {
                    send(requests, "{\"jsonrpc\":\"2.0\",\"id\":" + id +
                            ",\"method\":\"tools/call\",\"params\":{\"name\":\"concurrent\",\"arguments\":{}}}");
                }
                assertThat(allStarted.await(10, TimeUnit.SECONDS)).isTrue();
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
                server.close();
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
