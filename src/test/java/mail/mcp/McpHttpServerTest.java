package mail.mcp;

import mail.mcp.config.JsonConfig;
import mail.mcp.model.SyncStatus;
import mail.mcp.store.MessageStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

class McpHttpServerTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String VERSION = "2026-07-28";
    private final String token = UUID.randomUUID().toString();
    private URI endpoint;

    @Test
    void protectedHttpServesAllToolsWithClosedStdin(@TempDir Path dir) throws Exception {
        ProcessBuilder builder = McpStdioServerTest.serverBuilder(dir, true);
        builder.environment().put("MAIL_MCP_TRANSPORT", "http");
        builder.environment().put("MAIL_MCP_HTTP_PORT", "0");
        builder.environment().put("MAIL_MCP_HTTP_TOKEN", token);
        Path log = dir.resolve("server.log");
        Path local = dir.resolve("data/local");
        new MessageStore(local, new JsonConfig().mailMcpObjectMapper()).writeSyncStatus(
                new SyncStatus("failed", 1, Instant.now(), Instant.now(), List.of(), "rejected", true, "signingIn"));
        Process server = builder.redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try (var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
            server.getOutputStream().close();
            endpoint = awaitEndpoint(server, log);
            var discovery = request(1, "server/discover", null, Map.of());
            var denied = client.send(discovery.build(), HttpResponse.BodyHandlers.discarding());
            assertThat(denied.statusCode()).isEqualTo(401);
            assertThat(denied.headers().firstValue("WWW-Authenticate")).contains("Bearer");
            assertThat(client.send(discovery.setHeader("Authorization", "Bearer wrong").build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(401);
            discovery.setHeader("Authorization", "Bearer " + token);
            assertThat(client.send(discovery.copy().header("Origin", "https://example.com").build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(403);
            assertThat(client.send(discovery.copy().header("Origin", "http://localhost")
                    .header("Origin", "https://example.com").build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(403);
            assertThat(result(client.send(discovery.build(), HttpResponse.BodyHandlers.ofString()), 1)
                    .at("/supportedVersions/0").asString()).isEqualTo(VERSION);
            var list = request(2, "tools/list", null, Map.of()).header("Authorization", "Bearer " + token);
            assertThat(result(client.send(list.build(), HttpResponse.BodyHandlers.ofString()), 2)
                    .path("tools").size()).isEqualTo(10);

            var folders = client.sendAsync(tool(3, "listFolders", Map.of()), HttpResponse.BodyHandlers.ofString());
            var messages = call(client, 4, "listMessages", Map.of("folder", "f1")).get("messages");
            assertThat(messages.size()).isEqualTo(2);
            assertThat(result(folders.get(15, TimeUnit.SECONDS), 3)
                    .at("/structuredContent/folders/0/messages").asInt()).isEqualTo(2);
            String key = messages.get(0).get("key").asString();
            assertThat(call(client, 5, "listConnections", Map.of()).path("connections").size()).isEqualTo(3);
            assertThat(call(client, 6, "syncStatus", Map.of()).get("signInRejected").asBoolean()).isTrue();
            assertThat(call(client, 7, "sync", Map.of()).get("status").asString()).isEqualTo("refused");
            assertThat(call(client, 8, "search", Map.of("query", "password")).get("total").asInt()).isEqualTo(2);
            assertThat(call(client, 9, "summarizeSenders", Map.of()).get("messages").asInt()).isEqualTo(2);
            assertThat(call(client, 10, "getThread", Map.of("key", key)).get("total").asInt()).isEqualTo(1);
            var message = call(client, 11, "getMessage", Map.of("key", key));
            assertThat(message.get("body").asString()).contains("[redacted:password]");
            var attachment = call(client, 12, "getAttachment",
                    Map.of("key", key, "file", message.at("/attachments/0/file").asString()));
            assertThat(attachment.get("text").asString()).contains("[redacted:password]");
        } finally {
            server.destroy();
            if (!server.waitFor(10, TimeUnit.SECONDS)) {
                server.destroyForcibly().waitFor();
            }
        }
        assertThat(Files.readString(log)).doesNotContain(token, McpStdioServerTest.BODY_SECRET);
    }

    private static URI awaitEndpoint(Process server, Path log) throws Exception {
        var pattern = Pattern.compile("Tomcat started on port (\\d+)");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (server.isAlive() && System.nanoTime() < deadline) {
            var match = pattern.matcher(Files.readString(log));
            if (match.find()) {
                return URI.create("http://127.0.0.1:" + match.group(1) + "/mcp");
            }
            Thread.sleep(100);
        }
        throw new AssertionError("HTTP server did not start: " + Files.readString(log));
    }

    private HttpRequest.Builder request(int id, String method, String name, Map<String, String> arguments) {
        var body = JSON.createObjectNode().put("jsonrpc", "2.0").put("id", id).put("method", method);
        var params = body.putObject("params");
        var meta = params.putObject("_meta");
        meta.put("io.modelcontextprotocol/protocolVersion", VERSION);
        meta.putObject("io.modelcontextprotocol/clientCapabilities");
        var builder = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(15))
                .header("Content-Type", "application/json").header("Accept", "application/json, text/event-stream")
                .header("MCP-Protocol-Version", VERSION).header("Mcp-Method", method);
        if (name != null) {
            builder.header("Mcp-Name", name);
            var args = params.put("name", name).putObject("arguments");
            if (!name.equals("listConnections")) {
                args.put("connection", "local");
            }
            arguments.forEach(args::put);
        }
        return builder.POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
    }

    private HttpRequest tool(int id, String name, Map<String, String> arguments) {
        return request(id, "tools/call", name, arguments).header("Authorization", "Bearer " + token).build();
    }

    private JsonNode call(HttpClient client, int id, String name, Map<String, String> args) throws Exception {
        var result = result(client.send(tool(id, name, args), HttpResponse.BodyHandlers.ofString()), id);
        assertThat(result.path("isError").asBoolean()).isFalse();
        assertThat(JSON.readTree(result.at("/content/0/text").asString())).isEqualTo(result.get("structuredContent"));
        return result.get("structuredContent");
    }

    private static JsonNode result(HttpResponse<String> reply, int id) {
        assertThat(reply.statusCode()).isEqualTo(200);
        assertThat(reply.body()).doesNotContain(McpStdioServerTest.BODY_SECRET);
        var response = JSON.readTree(reply.body());
        assertThat(response.has("error")).isFalse();
        assertThat(response.get("id").asInt()).isEqualTo(id);
        return response.get("result");
    }
}
