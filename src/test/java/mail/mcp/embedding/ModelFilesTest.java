package mail.mcp.embedding;

import mail.mcp.TestSettings;
import mail.mcp.config.JsonConfig;
import mail.mcp.connections.AuthKind;
import mail.mcp.connections.ConnectionDefinition;
import mail.mcp.connections.ConnectionRegistry;
import mail.mcp.connections.ConnectionType;
import mail.mcp.connections.MailConnection;
import mail.mcp.convert.Pandoc;
import mail.mcp.store.MessageStore;
import mail.mcp.sync.FakeMailSource;
import mail.mcp.sync.SyncService;
import mail.mcp.sync.SyncStart;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class ModelFilesTest {
    private static final byte[] MODEL = "synthetic model.onnx bytes for loopback download tests".getBytes(StandardCharsets.UTF_8);
    private static final byte[] TOKENIZER = "{\"synthetic\":\"tokenizer\"}".getBytes(StandardCharsets.UTF_8);

    @TempDir Path temp;

    static ModelSpec fixtureSpec() {
        return new ModelSpec("user2-small", "user2-small-v1", 4096, "search_query: ", "search_document: ",
                "mean", 1, 4, true, "synthetic/repo", "rev-1", List.of(
                new ModelSpec.PinnedFile("onnx/model.onnx", "model.onnx", MODEL.length, sha(MODEL)),
                new ModelSpec.PinnedFile("onnx/tokenizer.json", "tokenizer.json", TOKENIZER.length, sha(TOKENIZER))));
    }

    private static String sha(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception e) { throw new AssertionError(e); }
    }

    private static Path modelDir(Path dataDir) { return dataDir.resolve("models").resolve("user2-small"); }

    @Test void fetchesMissingFilesOnlyOnIndexing() throws Exception {
        try (var server = new LoopbackServer()) {
            server.files.put("/synthetic/repo/resolve/rev-1/onnx/model.onnx", MODEL);
            server.files.put("/synthetic/repo/resolve/rev-1/onnx/tokenizer.json", TOKENIZER);
            var files = new ModelFiles(server.baseUrl(), HttpClient.newHttpClient(), Duration.ofSeconds(30));
            var spec = fixtureSpec();
            Path dataDir = temp.resolve("manual-built-in");
            Path dir = modelDir(dataDir);

            assertThatThrownBy(() -> files.verifyForRead(spec, dir))
                    .isInstanceOf(ModelUnavailableException.class).hasMessageContaining("missing");
            assertThat(server.count("/synthetic/repo/resolve/rev-1/onnx/model.onnx")).isZero();
            assertThat(dir).doesNotExist();

            files.ensureForIndexing(spec, dir);
            assertThat(dir.resolve("model.onnx")).hasContent(new String(MODEL, StandardCharsets.UTF_8));
            assertThat(dir.resolve("tokenizer.json")).hasContent(new String(TOKENIZER, StandardCharsets.UTF_8));
            assertThat(server.count("/synthetic/repo/resolve/rev-1/onnx/model.onnx")).isEqualTo(1);
            assertThat(server.count("/synthetic/repo/resolve/rev-1/onnx/tokenizer.json")).isEqualTo(1);
            files.ensureForIndexing(spec, dir);
            files.verifyForRead(spec, dir);
            assertThat(server.count("/synthetic/repo/resolve/rev-1/onnx/model.onnx")).isEqualTo(1);
            assertThat(server.count("/synthetic/repo/resolve/rev-1/onnx/tokenizer.json")).isEqualTo(1);

            // A matching manual installation of a built-in model is reused without a download.
            Path installed = modelDir(temp.resolve("installed-built-in"));
            Files.createDirectories(installed);
            Files.write(installed.resolve("model.onnx"), MODEL);
            Files.write(installed.resolve("tokenizer.json"), TOKENIZER);
            server.resetCounts();
            files.verifyForRead(spec, installed);
            files.ensureForIndexing(spec, installed);
            assertThat(server.totalRequests()).isZero();

            // Downloading reports byte progress and stays silent when already cached.
            List<String> reported = new ArrayList<>();
            Path progressDir = modelDir(temp.resolve("download-progress"));
            files.ensureForIndexing(spec, progressDir, (done, total) -> reported.add(done + "/" + total));
            long expectedTotal = MODEL.length + TOKENIZER.length;
            assertThat(reported).containsExactly(
                    "0/" + expectedTotal,
                    MODEL.length + "/" + expectedTotal,
                    expectedTotal + "/" + expectedTotal);
            reported.clear();
            files.ensureForIndexing(spec, progressDir, (done, total) -> reported.add(done + "/" + total));
            assertThat(reported).isEmpty();
            server.resetCounts();

            // A manual custom model has model.json and never downloads.
            Path customData = temp.resolve("custom");
            TestEmbeddings.install(customData, "manual-model", "manual-v1", 512, 2, 8);
            Path customDir = customData.resolve("models").resolve("manual-model");
            var customSpec = ModelCatalog.readCustomSpec(customDir, "manual-model");
            assertThat(customSpec.vectorVersion()).isEqualTo("manual-v1");
            assertThat(customSpec.maxTokens()).isEqualTo(512);
            assertThat(customSpec.cpuBatchSize()).isEqualTo(2);
            assertThat(customSpec.cudaBatchSize()).isEqualTo(8);
            files.ensureForIndexing(customSpec, customDir);
            files.verifyForRead(customSpec, customDir);
            assertThat(server.totalRequests()).isZero();
            Files.delete(customDir.resolve("model.onnx"));
            assertThatThrownBy(() -> files.verifyForRead(customSpec, customDir))
                    .isInstanceOf(ModelUnavailableException.class).hasMessageContaining("model.onnx");

            // Concurrent callers within one JVM fetch each missing file once.
            server.resetCounts();
            server.delayMs = 120;
            Path jvmDir = modelDir(temp.resolve("same-jvm"));
            var pool = Executors.newFixedThreadPool(4);
            var ready = new CountDownLatch(4);
            var go = new CountDownLatch(1);
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    files.ensureForIndexing(spec, jvmDir);
                    return null;
                }));
            }
            ready.await(10, TimeUnit.SECONDS);
            go.countDown();
            for (var future : futures) { future.get(30, TimeUnit.SECONDS); }
            pool.shutdownNow();
            assertThat(server.count("/synthetic/repo/resolve/rev-1/onnx/model.onnx")).isEqualTo(1);
            assertThat(server.count("/synthetic/repo/resolve/rev-1/onnx/tokenizer.json")).isEqualTo(1);

            // Separate processes sharing one directory also fetch each file once.
            server.resetCounts();
            server.delayMs = 200;
            Path processDir = modelDir(temp.resolve("two-processes"));
            String java = ProcessHandle.current().info().command().orElse("java");
            String classpath = System.getProperty("java.class.path");
            var first = new ProcessBuilder(java, "-cp", classpath, Fetcher.class.getName(),
                    server.baseUrl(), processDir.toString()).redirectErrorStream(true).start();
            var second = new ProcessBuilder(java, "-cp", classpath, Fetcher.class.getName(),
                    server.baseUrl(), processDir.toString()).redirectErrorStream(true).start();
            String firstOut = new String(first.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            String secondOut = new String(second.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertThat(first.waitFor(60, TimeUnit.SECONDS)).as(firstOut).isTrue();
            assertThat(second.waitFor(60, TimeUnit.SECONDS)).as(secondOut).isTrue();
            assertThat(first.exitValue()).as(firstOut).isZero();
            assertThat(second.exitValue()).as(secondOut).isZero();
            assertThat(server.count("/synthetic/repo/resolve/rev-1/onnx/model.onnx")).isEqualTo(1);
            assertThat(server.count("/synthetic/repo/resolve/rev-1/onnx/tokenizer.json")).isEqualTo(1);
        }

        // The MCP sync path prepares its selected model in the background before reading the mailbox.
        Path syncData = temp.resolve("sync-prep");
        TestEmbeddings.install(syncData, TestEmbeddings.MODEL_ID, "test-v1", 4096, 1, 1);
        var syncBackend = new TestEmbeddings.FakeBackend();
        syncBackend.dimension = 4;
        var loads = new AtomicInteger();
        var loadsBeforeSignIn = new AtomicInteger(-1);
        try (var embeddings = TestEmbeddings.create(TestEmbeddings.properties(syncData, TestEmbeddings.MODEL_ID),
                (dir, spec, device, nativeCache) -> {
                    loads.incrementAndGet();
                    return syncBackend;
                })) {
            var source = new FakeMailSource();
            source.putFolder("inbox", "INBOX", "7");
            mail.mcp.source.MailSource checkedSource = new mail.mcp.source.MailSource() {
                @Override public List<mail.mcp.source.RemoteFolder> folders() {
                    loadsBeforeSignIn.set(loads.get());
                    return source.folders();
                }
                @Override public mail.mcp.source.FolderChanges changes(mail.mcp.source.RemoteFolder f, String c, java.util.Set<String> k) {
                    return source.changes(f, c, k);
                }
                @Override public Map<String, mail.mcp.source.RemoteMessageInfo> metadata(mail.mcp.source.RemoteFolder f, String c, java.util.Collection<String> r) {
                    return source.metadata(f, c, r);
                }
                @Override public mail.mcp.source.Downloaded download(mail.mcp.source.RemoteFolder f, String r, Path t) {
                    return source.download(f, r, t);
                }
                @Override public void close() { source.close(); }
            };
            Path connectionDir = syncData.resolve("local");
            var definition = new ConnectionDefinition("local", null, ConnectionType.IMAP, AuthKind.APP_PASSWORD,
                    null, null, connectionDir, null);
            var registry = new ConnectionRegistry(List.of(definition), d -> new MailConnection(d, () -> checkedSource));
            var mapper = new JsonConfig().mailMcpObjectMapper();
            var sync = new SyncService(registry, () -> new Pandoc("unused"), mapper, embeddings, TestSettings.INDEXING);
            assertThat(sync.start("local").status()).isEqualTo(SyncStart.Status.STARTED);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (sync.runningHere("local") && System.nanoTime() < deadline) { Thread.sleep(10); }
            assertThat(sync.runningHere("local")).isFalse();
            assertThat(loadsBeforeSignIn.get()).as("model prepared before reading the mailbox").isEqualTo(1);
            assertThat(loads.get()).isEqualTo(1);
            assertThat(new MessageStore(connectionDir, mapper).readSyncStatus().orElseThrow().state())
                    .isEqualTo("completed");
        }
    }

    @Test void rejectsIncompleteOrMismatchedFiles() throws Exception {
        try (var server = new LoopbackServer()) {
            server.files.put("/synthetic/repo/resolve/rev-1/onnx/model.onnx", MODEL);
            server.files.put("/synthetic/repo/resolve/rev-1/onnx/tokenizer.json", TOKENIZER);
            var files = new ModelFiles(server.baseUrl(), HttpClient.newHttpClient(), Duration.ofSeconds(30));
            var spec = fixtureSpec();
            Path dir = modelDir(temp.resolve("corrupt"));
            files.ensureForIndexing(spec, dir);
            byte[] corrupt = MODEL.clone();
            corrupt[corrupt.length / 2] ^= 0x5a;
            Files.write(dir.resolve("model.onnx"), corrupt);
            server.resetCounts();

            assertThatThrownBy(() -> files.verifyForRead(spec, dir))
                    .isInstanceOf(ModelUnavailableException.class).hasMessageContaining("SHA-256");
            assertThat(server.totalRequests()).as("reads never repair or download").isZero();

            server.status = 500;
            assertThatThrownBy(() -> files.ensureForIndexing(spec, dir))
                    .isInstanceOf(ModelUnavailableException.class).hasMessageContaining("500");
            assertThat(server.count("/synthetic/repo/resolve/rev-1/onnx/model.onnx")).isEqualTo(1);
            assertThat(Files.readAllBytes(dir.resolve("model.onnx"))).isEqualTo(corrupt);
            assertNoTemp(dir);
            assertThatThrownBy(() -> files.verifyForRead(spec, dir)).isInstanceOf(ModelUnavailableException.class);

            server.status = 200;
            server.resetCounts();
            files.ensureForIndexing(spec, dir);
            assertThat(server.count("/synthetic/repo/resolve/rev-1/onnx/model.onnx")).isEqualTo(1);
            assertThat(server.count("/synthetic/repo/resolve/rev-1/onnx/tokenizer.json")).isZero();
            assertThat(Files.readAllBytes(dir.resolve("model.onnx"))).isEqualTo(MODEL);
            files.verifyForRead(spec, dir);

            // A missing file stays absent after a failed download; an interruption leaves no partial file.
            Files.delete(dir.resolve("tokenizer.json"));
            server.resetCounts();
            server.status = 500;
            assertThatThrownBy(() -> files.ensureForIndexing(spec, dir))
                    .isInstanceOf(ModelUnavailableException.class);
            assertThat(server.count("/synthetic/repo/resolve/rev-1/onnx/tokenizer.json")).isEqualTo(1);
            assertThat(dir.resolve("tokenizer.json")).doesNotExist();
            assertNoTemp(dir);
            server.status = 200;
            Files.delete(dir.resolve("model.onnx"));
            server.resetCounts();
            server.partialBytes = 7;
            assertThatThrownBy(() -> files.ensureForIndexing(spec, dir))
                    .isInstanceOf(ModelUnavailableException.class);
            assertThat(server.count("/synthetic/repo/resolve/rev-1/onnx/model.onnx")).isEqualTo(1);
            assertThat(dir.resolve("model.onnx")).doesNotExist();
            assertNoTemp(dir);
            server.partialBytes = -1;
            files.ensureForIndexing(spec, dir);
            files.verifyForRead(spec, dir);
        }

        // A loaded session is reused without rehashing or re-reading model files; a new process verifies again.
        Path data = temp.resolve("session-reuse");
        TestEmbeddings.install(data);
        var backend = new TestEmbeddings.FakeBackend();
        backend.dimension = 4;
        try (var service = TestEmbeddings.create(TestEmbeddings.properties(data, TestEmbeddings.MODEL_ID),
                (dir, spec, device, nativeCache) -> backend)) {
            service.prepareIndexing();
            Path modelFile = data.resolve("models").resolve(TestEmbeddings.MODEL_ID).resolve("model.onnx");
            Files.delete(modelFile);
            assertThat(service.queryVector("still works from the loaded session")).hasSize(4);
            assertThat(backend.opens.get()).isEqualTo(1);
        }
        try (var fresh = TestEmbeddings.create(TestEmbeddings.properties(data, TestEmbeddings.MODEL_ID),
                (dir, spec, device, nativeCache) -> backend)) {
            assertThatThrownBy(() -> fresh.queryVector("needs files"))
                    .isInstanceOf(ModelUnavailableException.class).hasMessageContaining("model.onnx");
        }
    }

    private static void assertNoTemp(Path dir) throws IOException {
        try (var files = Files.list(dir)) {
            assertThat(files.map(path -> path.getFileName().toString())
                    .filter(name -> name.endsWith(".part") || name.contains(".part"))).isEmpty();
        }
    }

    public static final class Fetcher {
        public static void main(String[] args) throws Exception {
            var files = new ModelFiles(args[0], HttpClient.newHttpClient(), Duration.ofSeconds(30));
            files.ensureForIndexing(fixtureSpec(), Path.of(args[1]));
        }
    }

    static final class LoopbackServer implements AutoCloseable {
        private final ServerSocket socket;
        private final ExecutorService pool = Executors.newCachedThreadPool();
        private final Thread accept;
        final Map<String, byte[]> files = new ConcurrentHashMap<>();
        private final Map<String, AtomicInteger> requests = new ConcurrentHashMap<>();
        volatile int status = 200;
        volatile int partialBytes = -1;
        volatile long delayMs;

        LoopbackServer() throws IOException {
            socket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
            accept = Thread.ofPlatform().daemon().unstarted(() -> {
                while (!socket.isClosed()) {
                    try {
                        Socket client = socket.accept();
                        pool.submit(() -> handle(client));
                    } catch (IOException e) {
                        if (!socket.isClosed()) { break; }
                    }
                }
            });
            accept.start();
        }

        String baseUrl() { return "http://127.0.0.1:" + socket.getLocalPort(); }

        int count(String path) { return requests.getOrDefault(path, new AtomicInteger()).get(); }

        int totalRequests() {
            return requests.values().stream().mapToInt(AtomicInteger::get).sum();
        }

        void resetCounts() { requests.clear(); }

        private void handle(Socket client) {
            try (client; InputStream in = new BufferedInputStream(client.getInputStream());
                 OutputStream out = client.getOutputStream()) {
                String requestLine = readLine(in);
                String path = requestLine.split(" ").length > 1 ? requestLine.split(" ")[1] : "";
                requests.computeIfAbsent(path, ignored -> new AtomicInteger()).incrementAndGet();
                if (delayMs > 0) {
                    try { Thread.sleep(delayMs); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                }
                if (status != 200) {
                    out.write(("HTTP/1.1 " + status + " Synthetic failure\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                            .getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    return;
                }
                byte[] body = files.get(path);
                if (body == null) {
                    out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                            .getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                    return;
                }
                out.write(("HTTP/1.1 200 OK\r\nContent-Length: " + body.length + "\r\nConnection: close\r\n\r\n")
                        .getBytes(StandardCharsets.US_ASCII));
                int length = partialBytes >= 0 ? Math.min(partialBytes, body.length) : body.length;
                out.write(body, 0, length);
                out.flush();
            } catch (IOException ignored) {
                // the client closed the connection
            }
        }

        private static String readLine(InputStream in) throws IOException {
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            int previous = -1;
            while (true) {
                int value = in.read();
                if (value == -1) { break; }
                if (previous == '\r' && value == '\n') {
                    byte[] bytes = line.toByteArray();
                    return new String(bytes, 0, Math.max(0, bytes.length - 1), StandardCharsets.US_ASCII);
                }
                line.write(value);
                previous = value;
            }
            return line.toString(StandardCharsets.US_ASCII);
        }

        @Override public void close() throws IOException {
            socket.close();
            pool.shutdownNow();
            accept.interrupt();
        }
    }
}
