package mail.mcp;

import mail.mcp.config.JsonConfig;
import mail.mcp.convert.Pandoc;
import mail.mcp.index.MailIndex;
import mail.mcp.model.LocalFolder;
import mail.mcp.model.MessageMeta;
import mail.mcp.model.MessageState;
import mail.mcp.store.MessageStore;
import mail.mcp.sync.MessageProcessor;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Starts the real server in a child JVM and talks MCP over its stdin/stdout, as an MCP client does.
 * Checks that stdout carries JSON-RPC only (no banner, no log line) and that {@code listConnections}
 * answers from configuration without secrets. No mail server is contacted.
 */
class McpStdioServerTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SECRET = "stdio-test-secret-value";
    static final String BODY_SECRET = "FictionOnlyStdioBodySecret";

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void listConnectionsWorksOverStdioAndStdoutIsPureJsonRpc(boolean redact, @TempDir Path dir) throws Exception {
        Path dataDir = dir.resolve("data");
        Process server = serverBuilder(dir, redact).start();
        exerciseStdio(server, dataDir, redact);
    }

    /** Both transports use the same synthetic mailbox and a separate JVM with isolated settings. */
    static ProcessBuilder serverBuilder(Path dir, boolean redact) throws Exception {
        Path dataDir = dir.resolve("data");
        Files.createDirectories(dataDir);
        Files.writeString(dataDir.resolve("connections.json"), """
                {"connections": {
                  "work": {"type": "ews", "url": "https://webmail.example.com/EWS/Exchange.asmx",
                           "username": "user", "password": "${MAIL_MCP_STDIO_TEST_PASSWORD}",
                           "description": "Work mail"},
                  "mailru": {"type": "imap", "host": "imap.mail.ru"},
                  "local": {"type": "imap", "host": "mail.example.com", "username": "${MAIL_MCP_STDIO_TEST_USERNAME}",
                            "password": "${MAIL_MCP_STDIO_TEST_PASSWORD}"}
                }}
                """);
        prepareLocalData(dataDir.resolve("local"));
        ProcessBuilder builder = applicationBuilder(dir);
        builder.environment().put("MAIL_MCP_DATA_DIR", dataDir.toString());
        builder.environment().put("MAIL_MCP_STDIO_TEST_PASSWORD", SECRET);
        builder.environment().put("MAIL_MCP_STDIO_TEST_USERNAME", "user@example.com");
        builder.environment().put("MAIL_MCP_REDACT_SECRETS", Boolean.toString(redact));
        builder.environment().remove("MAIL_MCP_CONNECTIONS_FILE");
        builder.environment().remove("SPRING_AI_MCP_SERVER_PROTOCOL");
        builder.environment().remove("MAIL_MCP_TRANSPORT");
        builder.environment().keySet().removeIf(key -> key.startsWith("MAIL_MCP_HTTP_"));
        return builder;
    }

    static ProcessBuilder applicationBuilder(Path dir) throws IOException {
        Path argFile = dir.resolve("java.args");
        // An argument file keeps the long test classpath off the Windows command line.
        Files.writeString(argFile, "-cp \"" + System.getProperty("java.class.path").replace("\\", "\\\\") + "\"\n");

        return new ProcessBuilder(
                ProcessHandle.current().info().command().orElse("java"),
                "@" + argFile, MailMcpServerApplication.class.getName());
    }

    private static void exerciseStdio(Process server, Path dataDir, boolean redact) throws Exception {
        ExecutorService io = Executors.newFixedThreadPool(2);
        StringBuilder stderr = new StringBuilder();
        io.submit(() -> drain(server.getErrorStream(), stderr));

        try (var liveWriter = MailIndex.openWriter(dataDir.resolve("local"));
             BufferedWriter requests = new BufferedWriter(new OutputStreamWriter(server.getOutputStream(), StandardCharsets.UTF_8));
             BufferedReader replies = new BufferedReader(new InputStreamReader(server.getInputStream(), StandardCharsets.UTF_8))) {
            List<String> stdout = new ArrayList<>();

            send(requests, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"server/discover\"}");
            JsonNode discovery = readResponse(io, replies, 1, stdout, stderr);
            assertThat(discovery.at("/result/supportedVersions/0").asString()).isEqualTo("2026-07-28");
            assertThat(discovery.at("/result/_meta/io.modelcontextprotocol~1serverInfo/name").asString())
                    .isEqualTo("mail-mcp-server");

            send(requests, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}");
            JsonNode tools = readResponse(io, replies, 2, stdout, stderr);
            // Not findValues("name"): the output schema has a "name" property object too.
            List<String> toolNames = new ArrayList<>();
            tools.at("/result/tools").forEach(tool -> toolNames.add(tool.get("name").asString()));
            assertThat(toolNames).hasSize(10).containsExactlyInAnyOrder("listConnections", "sync", "syncStatus", "listFolders", "listMessages", "getMessage", "search", "summarizeSenders", "getAttachment", "getThread");
            for (var tool : tools.at("/result/tools")) {
                String name = tool.path("name").asString();
                if (name.equals("getMessage") || name.equals("getAttachment")) {
                    assertThat(tool.at("/inputSchema/properties").toString()).contains("chunk").doesNotContain("offset", "maxChars");
                    assertThat(tool.at("/inputSchema/required").toString()).doesNotContain("chunk");
                    assertThat(tool.path("outputSchema").toString()).contains("chunk", "totalChunks", "breadcrumb", "nextChunk")
                            .doesNotContain("nextOffset", "textLength", "bodyLength", "textPath");
                } else if (name.equals("search")) {
                    assertThat(tool.at("/inputSchema/properties").toString()).contains("offset", "limit");
                    assertThat(tool.path("outputSchema").toString()).contains("snippetChunk", "breadcrumb", "nextOffset");
                }
            }
            JsonNode threadTool = java.util.stream.StreamSupport.stream(tools.at("/result/tools").spliterator(), false)
                    .filter(tool -> tool.path("name").asString().equals("getThread")).findFirst().orElseThrow();
            assertThat(threadTool.at("/inputSchema/required").toString()).contains("connection", "key").doesNotContain("offset", "limit");
            assertThat(threadTool.at("/annotations/readOnlyHint").asBoolean()).isTrue();
            assertThat(threadTool.at("/annotations/destructiveHint").asBoolean()).isFalse();
            assertThat(threadTool.at("/annotations/idempotentHint").asBoolean()).isTrue();
            JsonNode threadCardSchema = threadTool.at("/outputSchema/properties/messages/items/properties");
            for (String field : List.of("key", "folder", "date", "from", "subject", "hasAttachments", "state", "localPath")) {
                assertThat(threadCardSchema.has(field)).as("thread card field %s", field).isTrue();
            }
            assertThat(threadCardSchema.toString()).doesNotContain("messageId", "inReplyTo", "references", "body");
            for (String name : List.of("listMessages", "getMessage", "search", "getThread")) {
                var tool = java.util.stream.StreamSupport.stream(tools.at("/result/tools").spliterator(), false)
                        .filter(t -> t.path("name").asString().equals(name)).findFirst().orElseThrow();
                var schema = tool.path("outputSchema");
                if (name.equals("listMessages") || name.equals("getThread")) { schema = schema.at("/properties/messages/items"); }
                if (name.equals("search")) { schema = schema.at("/properties/hits/items"); }
                for (String flag : List.of("read", "flagged")) {
                    assertThat(schema.at("/properties/" + flag + "/type").toString()).contains("boolean");
                    assertThat(schema.path("required").toString()).doesNotContain("\"" + flag + "\"");
                }
            }
            JsonNode searchTool = java.util.stream.StreamSupport.stream(tools.at("/result/tools").spliterator(), false)
                    .filter(tool -> tool.path("name").asString().equals("search")).findFirst().orElseThrow();
            assertThat(searchTool.at("/inputSchema/required").toString()).doesNotContain("query", "since", "until");
            JsonNode listTool = java.util.stream.StreamSupport.stream(tools.at("/result/tools").spliterator(), false).filter(tool -> tool.path("name").asString().equals("listMessages")).findFirst().orElseThrow();
            assertThat(listTool.at("/inputSchema/required").toString()).doesNotContain("since", "until");
            JsonNode hitSchema = searchTool.at("/outputSchema/properties/hits/items");
            assertThat(hitSchema.at("/properties/snippetAttachmentFile").isMissingNode()).isFalse();
            assertThat(hitSchema.at("/properties/snippetAttachmentName").isMissingNode()).isFalse();
            assertThat(hitSchema.path("required").toString()).doesNotContain("snippetAttachmentFile", "snippetAttachmentName");
            for (var schema : List.of(hitSchema, threadTool.at("/outputSchema/properties/messages/items"))) {
                assertThat(schema.at("/properties/copies/type").asString()).isEqualTo("array");
                assertThat(schema.path("required").toString()).doesNotContain("\"copies\"");
                var copy = schema.at("/properties/copies/items");
                for (String property : List.of("key", "folder")) {
                    assertThat(copy.at("/properties/" + property + "/type").asString()).isEqualTo("string");
                    assertThat(copy.path("required").toString()).contains("\"" + property + "\"");
                }
            }

            send(requests, "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\","
                    + "\"params\":{\"name\":\"listConnections\",\"arguments\":{}}}");
            JsonNode call = readResponse(io, replies, 3, stdout, stderr);
            JsonNode connections = call.at("/result/structuredContent/connections");
            assertThat(connections.size()).isEqualTo(3);
            assertThat(connections.get(0).get("name").asString()).isEqualTo("work");
            assertThat(connections.get(1).get("name").asString()).isEqualTo("mailru");
            assertThat(connections.get(1).get("configError").asString()).isEqualTo("no 'username'");

            // Pipeline independent calls in one session. Match replies by id, in either order.
            sendCall(requests, 4, "listFolders", "{\"connection\":\"local\"}");
            sendCall(requests, 5, "listMessages", "{\"connection\":\"local\",\"folder\":\"f1\"}");
            var results = new HashMap<Integer, JsonNode>();
            for (int i = 0; i < 2; i++) {
                JsonNode reply = readResponse(io, replies, null, stdout, stderr);
                assertThat(reply.at("/result/isError").asBoolean()).isFalse();
                results.put(reply.get("id").asInt(), reply.at("/result/structuredContent"));
            }
            assertThat(results).containsOnlyKeys(4, 5);
            JsonNode folders = results.get(4);
            assertThat(folders.at("/folders/0/messages").asInt()).isEqualTo(2);
            assertThat(folders.at("/folders/0/synced").asBoolean()).isTrue();
            JsonNode messages = results.get(5);
            assertThat(messages.at("/messages").size()).isEqualTo(2);
            JsonNode dateOnly = call(requests, io, replies, stderr, stdout, 30, "search", "{\"connection\":\"local\",\"since\":\"1900-01-01\",\"until\":\"2100-01-01\"}");
            assertThat(dateOnly.has("query")).isFalse(); assertThat(dateOnly.path("total").asInt()).isEqualTo(2);
            assertThat(dateOnly.at("/hits/0/score").asDouble()).isZero(); assertThat(dateOnly.at("/hits/0").has("snippet")).isFalse();
            assertThat(dateOnly.at("/hits/0").has("snippetAttachmentFile")).isFalse();
            assertThat(dateOnly.at("/hits/0").has("snippetAttachmentName")).isFalse();
            assertThat(dateOnly.at("/hits/0").has("copies")).isFalse();
            for (var card : messages.path("messages")) {
                var detail = call(requests, io, replies, stderr, stdout, 40, "getMessage",
                        "{\"connection\":\"local\",\"key\":\"" + card.path("key").asString() + "\"}");
                var conversation = call(requests, io, replies, stderr, stdout, 41, "getThread",
                        "{\"connection\":\"local\",\"key\":\"" + card.path("key").asString() + "\"}");
                var dated = java.util.stream.StreamSupport.stream(dateOnly.path("hits").spliterator(), false)
                        .filter(c -> c.path("key").equals(card.path("key"))).findFirst().orElseThrow();
                for (String flag : List.of("read", "flagged")) {
                    assertThat(detail.path(flag)).isEqualTo(card.path(flag));
                    assertThat(conversation.at("/messages/0").path(flag)).isEqualTo(card.path(flag));
                    assertThat(dated.path(flag)).isEqualTo(card.path(flag));
                    if (card.has(flag)) { assertThat(card.path(flag).isBoolean()).isTrue(); }
                }
            }
            assertThat(java.util.stream.StreamSupport.stream(messages.path("messages").spliterator(), false)
                    .filter(c -> c.has("read")).count()).isEqualTo(1);
            assertThat(java.util.stream.StreamSupport.stream(messages.path("messages").spliterator(), false)
                    .filter(c -> c.path("flagged").isBoolean() && !c.path("flagged").asBoolean()).count()).isEqualTo(1);
            String key = messages.at("/messages/0/key").asString();
            JsonNode thread = call(requests, io, replies, stderr, stdout, 31, "getThread",
                    "{\"connection\":\"local\",\"key\":\"" + key + "\"}");
            assertThat(thread.path("total").asInt()).isEqualTo(1);
            assertThat(thread.path("connection").asString()).isEqualTo("local");
            assertThat(thread.path("key").asString()).isEqualTo(key);
            assertThat(thread.path("offset").asInt()).isZero();
            assertThat(thread.has("nextOffset")).isFalse();
            assertThat(thread.path("messages").size()).isEqualTo(1);
            assertThat(thread.at("/messages/0/key").asString()).isEqualTo(key);
            assertThat(thread.at("/messages/0/folder").asString()).isEqualTo("f1");
            assertThat(thread.at("/messages/0/date")).isEqualTo(messages.at("/messages/0/date"));
            assertThat(thread.at("/messages/0/subject")).isEqualTo(messages.at("/messages/0/subject"));
            assertThat(thread.at("/messages/0/from")).isEqualTo(messages.at("/messages/0/from"));
            assertThat(thread.at("/messages/0/state").asString()).isEqualTo("converted");
            assertThat(thread.at("/messages/0/hasAttachments").asBoolean()).isTrue();
            assertThat(thread.at("/messages/0").has("copies")).isFalse();
            assertThat(Path.of(thread.at("/messages/0/localPath").asString())).isDirectory();
            assertThat(thread.toString()).doesNotContain("messageId", "inReplyTo", "references", "body");
            var threadResponse = JSON.readTree(stdout.getLast());
            assertThat(JSON.readTree(threadResponse.at("/result/content/0/text").asString())).isEqualTo(thread);
            JsonNode message = call(requests, io, replies, stderr, stdout, 6, "getMessage",
                    "{\"connection\":\"local\",\"key\":\"" + key + "\",\"chunk\":0}");
            assertThat(message.get("body").asString()).isNotBlank();
            assertThat(message.path("totalChunks").asInt()).isOne();
            assertThat(Path.of(message.get("localPath").asString())).isDirectory();
            JsonNode status = call(requests, io, replies, stderr, stdout, 7, "syncStatus",
                    "{\"connection\":\"local\"}");
            assertThat(status.get("state").asString()).isEqualTo("never");
            JsonNode counts = call(requests, io, replies, stderr, stdout, 60, "summarizeSenders",
                    "{\"connection\":\"local\"}");
            assertThat(counts.get("messages").asInt()).isEqualTo(2);
            // Refuse the synthetic run before looking up credentials or opening a mail source.
            new MessageStore(dataDir.resolve("local"), new JsonConfig().mailMcpObjectMapper())
                    .writeSyncStatus(new mail.mcp.model.SyncStatus("failed", 1, Instant.now(), Instant.now(),
                            List.of(), "rejected", true, "signingIn"));
            JsonNode sync = call(requests, io, replies, stderr, stdout, 61, "sync", "{\"connection\":\"local\"}");
            assertThat(sync.path("status").asString()).isEqualTo("refused");
            // Verify thrown IllegalArgumentException is an MCP tool error, without a network call.
            send(requests, "{\"jsonrpc\":\"2.0\",\"id\":8,\"method\":\"tools/call\","
                    + "\"params\":{\"name\":\"listMessages\",\"arguments\":{\"connection\":\"local\",\"folder\":\"missing\"}}}");
            JsonNode invalid = readResponse(io, replies, 8, stdout, stderr);
            assertThat(invalid.at("/result/isError").asBoolean()).isTrue();
            assertThat(invalid.at("/result/content/0/text").asString()).contains("Unknown folder key");

            JsonNode search = call(requests, io, replies, stderr, stdout, 9, "search",
                    "{\"connection\":\"local\",\"query\":\"sender@example.com\",\"field\":\"from\"}");
            assertThat(search.get("total").asInt()).isEqualTo(2);
            for (var hit : search.path("hits")) {
                var card = java.util.stream.StreamSupport.stream(messages.path("messages").spliterator(), false)
                        .filter(c -> c.path("key").equals(hit.path("key"))).findFirst().orElseThrow();
                assertThat(hit.path("read")).isEqualTo(card.path("read"));
                assertThat(hit.path("flagged")).isEqualTo(card.path("flagged"));
            }
            assertThat(search.at("/hits/0/folder").asString()).isEqualTo("f1");
            assertThat(Path.of(search.at("/hits/0/localPath").asString())).isDirectory();

            String attachmentFile = message.at("/attachments/0/file").asString();
            JsonNode attachment = call(requests, io, replies, stderr, stdout, 10, "getAttachment",
                    "{\"connection\":\"local\",\"key\":\"" + key + "\",\"file\":\"" + attachmentFile + "\",\"chunk\":0}");
            assertThat(attachment.get("file").asString()).isEqualTo(attachmentFile);
            assertThat(Path.of(attachment.get("path").asString())).isRegularFile();
            assertThat(attachment.get("text").asString()).startsWith("Synthetic ");
            assertThat(attachment.path("totalChunks").asInt()).isOne();

            JsonNode fullMessage = call(requests, io, replies, stderr, stdout, 11, "getMessage",
                    "{\"connection\":\"local\",\"key\":\"" + key + "\"}");
            JsonNode fullAttachment = call(requests, io, replies, stderr, stdout, 12, "getAttachment",
                    "{\"connection\":\"local\",\"key\":\"" + key + "\",\"file\":\"" + attachmentFile + "\"}");
            JsonNode passwordSearch = call(requests, io, replies, stderr, stdout, 13, "search",
                    "{\"connection\":\"local\",\"query\":\"password\",\"field\":\"body\"}");
            assertThat(passwordSearch.path("total").asInt()).isEqualTo(2);
            assertThat(passwordSearch.at("/hits/0").has("snippetAttachmentFile")).isFalse();
            assertThat(passwordSearch.at("/hits/0").has("snippetAttachmentName")).isFalse();
            for (String field : List.of("any", "attachmentText")) {
                int id = field.equals("any") ? 14 : 15;
                JsonNode attachmentSearch = call(requests, io, replies, stderr, stdout, id, "search",
                        "{\"connection\":\"local\",\"query\":\"Synthetic\",\"field\":\"" + field + "\"}");
                assertThat(attachmentSearch.path("total").asInt()).isEqualTo(2);
                var hits = attachmentSearch.path("hits");
                hits.forEach(hit -> {
                    assertThat(hit.path("snippet").asString()).contains("**Synthetic**");
                    assertThat(hit.path("snippetAttachmentFile").asString()).isNotBlank();
                    assertThat(hit.path("snippetAttachmentName").asString()).isNotBlank();
                });
                JsonNode response = JSON.readTree(stdout.getLast());
                var textResult = JSON.readTree(response.at("/result/content/0/text").asString());
                assertThat(textResult).isEqualTo(attachmentSearch);
                assertThat(textResult.at("/hits/0/snippetAttachmentFile").asString())
                        .isEqualTo(hits.get(0).path("snippetAttachmentFile").asString());
                assertThat(textResult.at("/hits/0/snippetAttachmentName").asString())
                        .isEqualTo(hits.get(0).path("snippetAttachmentName").asString());
            }
            if (redact) {
                assertThat(fullMessage.path("body").asString()).contains("[redacted:password]").doesNotContain(BODY_SECRET);
                assertThat(fullAttachment.path("text").asString()).contains("[redacted:password]").doesNotContain(BODY_SECRET);
                // Includes both structuredContent and serialized text content, across every tool call.
                assertThat(String.join("\n", stdout)).doesNotContain(BODY_SECRET);
            } else {
                assertThat(fullMessage.path("body").asString()).contains(BODY_SECRET);
                assertThat(fullAttachment.path("text").asString()).contains(BODY_SECRET);
            }
            assertThat(Path.of(fullMessage.path("localPath").asString()).resolve("body.md")).doesNotExist();
            assertThat(fullAttachment.has("textPath")).isFalse();

            var copyKeys = java.util.stream.IntStream.range(1, 4)
                    .mapToObj(i -> new java.util.UUID(0, i).toString()).toList();
            for (int i = 0; i < copyKeys.size(); i++) {
                liveWriter.put(new MessageMeta(copyKeys.get(i), "f" + (i + 2), "INBOX", "copy" + i, 0, null,
                                Instant.now(), MessageState.CONVERTED, null),
                        new mail.mcp.model.MailMessage("Copies", List.of(new mail.mcp.model.Address(null, "user@example.com")),
                                null, null, Instant.parse("2026-10-26T00:00:00Z"), "<copies@example.com>", null, null, null),
                        mail.mcp.convert.MarkdownChunker.split(null, "Copyneedle", TestSettings.CHUNK_SIZE));
            }
            liveWriter.commit();
            var groupedSearch = call(requests, io, replies, stderr, stdout, 50, "search",
                    "{\"connection\":\"local\",\"query\":\"Copyneedle\",\"field\":\"body\"}");
            assertThat(groupedSearch.path("total").asInt()).isEqualTo(1);
            assertThat(groupedSearch.at("/hits/0/key").asString()).isEqualTo(copyKeys.getFirst());
            assertThat(groupedSearch.at("/hits/0/copies").size()).isEqualTo(2);
            assertThat(groupedSearch.at("/hits/0/copies/0/key").asString()).isEqualTo(copyKeys.get(1));
            assertThat(groupedSearch.at("/hits/0/copies/0/folder").asString()).isEqualTo("f3");
            assertThat(groupedSearch.path("nextOffset").isNull()).isTrue();
            assertThat(JSON.readTree(JSON.readTree(stdout.getLast()).at("/result/content/0/text").asString())).isEqualTo(groupedSearch);
            var groupedThread = call(requests, io, replies, stderr, stdout, 51, "getThread",
                    "{\"connection\":\"local\",\"key\":\"" + copyKeys.getLast() + "\"}");
            assertThat(groupedThread.path("total").asInt()).isEqualTo(1);
            assertThat(groupedThread.at("/messages/0/copies")).isEqualTo(groupedSearch.at("/hits/0/copies"));
            assertThat(groupedThread.at("/messages/0/key").asString()).isEqualTo(copyKeys.getFirst());
            assertThat(JSON.readTree(JSON.readTree(stdout.getLast()).at("/result/content/0/text").asString())).isEqualTo(groupedThread);

            assertThat(stdout).allSatisfy(line -> assertThat(JSON.readTree(line).get("jsonrpc").asString()).isEqualTo("2.0"));
            assertThat(String.join("\n", stdout)).doesNotContain(SECRET, "webmail.example.com", "imap.mail.ru");
        } finally {
            server.destroy();
            if (!server.waitFor(10, TimeUnit.SECONDS)) {
                server.destroyForcibly();
            }
            io.shutdownNow();
        }
        assertThat(Files.readString(dataDir.resolve("logs").resolve("mail-mcp-server.log")))
                .contains("Configured connections: work -> ews/ntlm")
                .doesNotContain(SECRET);
    }

    @org.junit.jupiter.api.Test
    void dateArgumentsAreOptionalAndDateOnlySearchWorks(@TempDir Path dir) throws Exception {
        listConnectionsWorksOverStdioAndStdoutIsPureJsonRpc(false, dir);
    }

    @org.junit.jupiter.api.Test
    void threadToolHasSchemaAndReturnsStructuredCards(@TempDir Path dir) throws Exception {
        listConnectionsWorksOverStdioAndStdoutIsPureJsonRpc(false, dir);
    }

    @org.junit.jupiter.api.Test void exposesOnlyChunkTextNavigation(@TempDir Path dir) throws Exception {
        listConnectionsWorksOverStdioAndStdoutIsPureJsonRpc(false, dir);
    }

    private static void prepareLocalData(Path dir) throws Exception {
        var store = new MessageStore(dir, new JsonConfig().mailMcpObjectMapper());
        store.saveFolders(List.of(new LocalFolder("f1", "INBOX", "INBOX", "7")));
        try (var index = MailIndex.openWriter(dir)) {
            for (String fixture : List.of("M01-rfc2231-continuations.eml", "M16-unsafe-filenames.eml")) {
                String key = store.newKey();
                Files.copy(Path.of("testdata/mime", fixture), store.createMessageDir(key).resolve(MessageStore.MESSAGE_FILE));
                var meta = new MessageMeta(key, "f1", "INBOX", fixture, 0, null, Instant.now(), MessageState.DOWNLOADED, null, null,
                        fixture.startsWith("M01") ? Boolean.TRUE : null, fixture.startsWith("M01") ? Boolean.FALSE : Boolean.TRUE);
                store.writeMeta(meta);
                var processed = new MessageProcessor(store, new Pandoc("unused"), TestSettings.INDEXING).process(meta);
                var attachment = processed.message().attachments().getFirst();
                var chunks = new ArrayList<mail.mcp.model.MailChunk>();
                chunks.add(new mail.mcp.model.MailChunk(null, 0, null, processed.chunks().getFirst().text() + "\nPassword: " + BODY_SECRET));
                chunks.add(new mail.mcp.model.MailChunk(attachment.file(), 0, null, "Synthetic attachment Markdown\nPassword: " + BODY_SECRET));
                index.put(processed.meta(), processed.message(), chunks);
            }
            index.commit();
        }
    }

    private static JsonNode call(BufferedWriter requests, ExecutorService io, BufferedReader replies,
                                 StringBuilder stderr, List<String> stdout, int id, String name, String arguments)
            throws Exception {
        sendCall(requests, id, name, arguments);
        JsonNode response = readResponse(io, replies, id, stdout, stderr);
        assertThat(response.at("/result/isError").asBoolean()).isFalse();
        return response.at("/result/structuredContent");
    }

    private static void sendCall(BufferedWriter requests, int id, String name, String arguments) throws IOException {
        send(requests, "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"" + name + "\",\"arguments\":" + arguments + "}}");
    }

    private static void send(BufferedWriter requests, String message) throws IOException {
        var request = (tools.jackson.databind.node.ObjectNode) JSON.readTree(message);
        var meta = request.withObject("/params").putObject("_meta");
        meta.put("io.modelcontextprotocol/protocolVersion", "2026-07-28");
        meta.putObject("io.modelcontextprotocol/clientCapabilities");
        meta.putObject("io.modelcontextprotocol/clientInfo").put("name", "stdio-test").put("version", "1");
        requests.write(JSON.writeValueAsString(request));
        requests.newLine();
        requests.flush();
    }

    /** A null id accepts the next response in a batch. Keep every stdout line for checks. */
    private static JsonNode readResponse(ExecutorService io, BufferedReader replies, Integer id, List<String> stdout,
                                         StringBuilder stderr) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (System.nanoTime() < deadline) {
            Future<String> next = io.submit(replies::readLine);
            String line = next.get(60, TimeUnit.SECONDS);
            assertThat(line).as("server closed stdout; stderr:%n%s", stderr).isNotNull();
            stdout.add(line);
            JsonNode message = JSON.readTree(line);
            if (message.has("id") && (id == null || message.get("id").asInt() == id)) {
                assertThat(message.has("error")).as("error response: %s", line).isFalse();
                JsonNode result = message.path("result");
                if (result.has("structuredContent")) {
                    assertThat(JSON.readTree(result.at("/content/0/text").asString()))
                            .isEqualTo(result.get("structuredContent"));
                }
                return message;
            }
        }
        throw new AssertionError("no response with id " + id + "; stderr:\n" + stderr);
    }

    private static void drain(InputStream in, StringBuilder sink) {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                synchronized (sink) {
                    sink.append(line).append('\n');
                }
            }
        } catch (IOException ignored) {
            // the process ended
        }
    }

    @org.junit.jupiter.api.Test
    void copiesAreOptionalInSearchAndThreadSchemas(@TempDir Path dir) throws Exception {
        listConnectionsWorksOverStdioAndStdoutIsPureJsonRpc(false, dir);
    }

    @org.junit.jupiter.api.Test
    void messageFlagsAreOptionalBooleansInSchemaAndContent(@TempDir Path dir) throws Exception {
        listConnectionsWorksOverStdioAndStdoutIsPureJsonRpc(false, dir);
    }

}
