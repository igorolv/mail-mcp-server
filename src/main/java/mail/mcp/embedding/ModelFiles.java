package mail.mcp.embedding;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Verifies, downloads and atomically replaces model files. Adapted from {@code HuggingFace} and
 * {@code OnnxEmbeddingModel} in lucene-rag-server ({@code C:\git\lucene-rag-server}, 644ddad).
 *
 * <p>Only indexing may download and repair built-in catalog files. Reads verify the pins without
 * writes. Downloads are serialized by a process-local lock first and then a blocking file lock in
 * the model directory; files are rechecked under the lock so waiting processes reuse a verified copy.
 */
public final class ModelFiles {
    public static final String LOCK_FILE = ".download.lock";
    private static final ConcurrentHashMap<Path, ReentrantLock> JVM_LOCKS = new ConcurrentHashMap<>();
    private final String baseUrl;
    private final HttpClient http;
    private final Duration requestTimeout;

    public ModelFiles(Duration connectTimeout, Duration requestTimeout) {
        this(ModelCatalog.HUGGING_FACE, HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(connectTimeout).build(), requestTimeout);
    }

    /** Test seam: a loopback base URL and the caller's HTTP client. Production keeps HTTPS Hugging Face. */
    public ModelFiles(String baseUrl, HttpClient http, Duration requestTimeout) {
        this.requestTimeout = requestTimeout;
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.http = http;
    }

    public Path modelDir(Path dataDir, String id) {
        return dataDir.resolve(ModelCatalog.NONE.equals(id) ? "" : "models").resolve(id);
    }

    /** Fails without writing when any required file is missing or does not match the pins. */
    public void verifyForRead(ModelSpec spec, Path dir) {
        if (spec.builtIn()) {
            for (var file : spec.files()) {
                Path target = dir.resolve(file.localName());
                String problem = problem(file, target);
                if (problem != null) {
                    throw new ModelUnavailableException("Model '" + spec.id() + "' file " + target
                            + " is " + problem + "; run a sync or 'mail-reindex <connection>' to restore built-in model files");
                }
            }
        } else {
            verifyCustom(spec, dir);
        }
    }

    /** Progress callback while downloading missing or corrupt built-in model files. */
    @FunctionalInterface
    public interface DownloadProgress {
        void accept(long completedBytes, long totalBytes);
    }

    private static final long PROGRESS_STEP_BYTES = 1L << 20;

    /** Prepares files for an indexing operation; only built-in models are downloaded or repaired. */
    public void ensureForIndexing(ModelSpec spec, Path dir) {
        ensureForIndexing(spec, dir, (completed, total) -> { });
    }

    /** Prepares files for an indexing operation, reporting downloaded bytes when fetching built-in files. */
    public void ensureForIndexing(ModelSpec spec, Path dir, DownloadProgress progress) {
        if (!spec.builtIn()) {
            verifyCustom(spec, dir);
            return;
        }
        if (allPinnedValid(spec, dir)) { return; }
        DownloadProgress listener = progress == null ? (completed, total) -> { } : progress;
        Path key = dir.toAbsolutePath().normalize();
        ReentrantLock jvmLock = JVM_LOCKS.computeIfAbsent(key, ignored -> new ReentrantLock());
        jvmLock.lock();
        try {
            if (allPinnedValid(spec, dir)) { return; }
            try {
                Files.createDirectories(dir);
            } catch (IOException e) {
                throw new ModelUnavailableException("Cannot create model directory " + dir + ": " + e.getMessage(), e);
            }
            Path lockPath = dir.resolve(LOCK_FILE);
            try (FileChannel channel = FileChannel.open(lockPath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 FileLock ignored = channel.lock()) {
                var missing = spec.files().stream()
                        .filter(file -> problem(file, dir.resolve(file.localName())) != null)
                        .toList();
                if (missing.isEmpty()) { return; }
                long totalBytes = missing.stream().mapToLong(ModelSpec.PinnedFile::size).sum();
                listener.accept(0, totalBytes);
                long downloadedBase = 0;
                for (var file : missing) {
                    Path target = dir.resolve(file.localName());
                    downloadReplacement(spec, file, target, downloadedBase, totalBytes, listener);
                    downloadedBase += file.size();
                    listener.accept(downloadedBase, totalBytes);
                }
            } catch (IOException e) {
                throw new ModelUnavailableException("Cannot prepare model '" + spec.id() + "' files in " + dir
                        + ": " + e.getMessage(), e);
            }
        } finally {
            jvmLock.unlock();
        }
    }

    private static void verifyCustom(ModelSpec spec, Path dir) {
        if (!Files.isDirectory(dir)) {
            throw new ModelUnavailableException("Manual embedding model '" + spec.id() + "' directory is missing: " + dir);
        }
        List<String> required = List.of(ModelCatalog.CONFIG_FILE, ModelCatalog.MODEL_FILE, ModelCatalog.TOKENIZER_FILE);
        for (String name : required) {
            Path file = dir.resolve(name);
            if (!Files.isRegularFile(file)) {
                throw new ModelUnavailableException("Manual embedding model '" + spec.id() + "' is missing " + name
                        + " in " + dir);
            }
            try {
                if (Files.size(file) == 0) {
                    throw new ModelUnavailableException("Manual embedding model '" + spec.id() + "' file " + file
                            + " is empty");
                }
            } catch (IOException e) {
                throw new ModelUnavailableException("Cannot read model file " + file + ": " + e.getMessage(), e);
            }
        }
        // Recheck the manual configuration itself, not only the already parsed copy.
        ModelCatalog.readCustomSpec(dir, spec.id());
    }

    private boolean allPinnedValid(ModelSpec spec, Path dir) {
        for (var file : spec.files()) {
            if (problem(file, dir.resolve(file.localName())) != null) { return false; }
        }
        return true;
    }

    /** @return null when the file has the pinned size and SHA-256, otherwise what is wrong */
    private static String problem(ModelSpec.PinnedFile file, Path target) {
        try {
            if (!Files.isRegularFile(target)) { return "missing"; }
            if (Files.size(target) != file.size()) { return "a different size than expected"; }
            if (!sha256(target).equalsIgnoreCase(file.sha256())) { return "corrupt (SHA-256 mismatch)"; }
            return null;
        } catch (IOException e) {
            return "unreadable (" + e.getClass().getSimpleName() + ")";
        }
    }

    private void downloadReplacement(ModelSpec spec, ModelSpec.PinnedFile file, Path target,
                                     long downloadedBase, long totalBytes, DownloadProgress progress) throws IOException {
        String url = baseUrl + "/" + spec.repository() + "/resolve/" + spec.revision() + "/" + file.remotePath();
        Path temp = Files.createTempFile(target.getParent(), "." + target.getFileName() + ".", ".part");
        try {
            HttpResponse<InputStream> response;
            try {
                response = http.send(HttpRequest.newBuilder(URI.create(url)).timeout(requestTimeout)
                        .GET().build(), HttpResponse.BodyHandlers.ofInputStream());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted downloading " + file.localName(), e);
            }
            try (InputStream body = response.body()) {
                if (response.statusCode() != 200) {
                    throw new IOException("GET " + url + " answered " + response.statusCode());
                }
                MessageDigest digest = digest();
                long size = 0;
                long lastReported = 0;
                try (OutputStream out = Files.newOutputStream(temp,
                        StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
                    byte[] buffer = new byte[1 << 16];
                    int read;
                    while ((read = body.read(buffer)) != -1) {
                        size += read;
                        if (size > file.size()) {
                            throw new IOException(file.localName() + " from " + url + " is larger than the pinned "
                                    + file.size() + " bytes");
                        }
                        digest.update(buffer, 0, read);
                        out.write(buffer, 0, read);
                        if (size - lastReported >= PROGRESS_STEP_BYTES) {
                            lastReported = size;
                            progress.accept(downloadedBase + size, totalBytes);
                        }
                    }
                }
                String hash = HexFormat.of().formatHex(digest.digest());
                if (size != file.size() || !hash.equalsIgnoreCase(file.sha256())) {
                    throw new IOException(file.localName() + " from " + url + " is not the pinned file (" + size
                            + " bytes, SHA-256 " + hash + "; expected " + file.size() + " bytes, SHA-256 "
                            + file.sha256() + ")");
                }
            }
            try {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                throw new IOException("Atomic replacement is not supported for " + target, e);
            }
        } finally {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException ignored) {
                // The temporary file is hidden and never loaded.
            }
        }
    }

    public static String sha256(Path file) throws IOException {
        MessageDigest digest = digest();
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buffer = new byte[1 << 16];
            int read;
            while ((read = in.read(buffer)) != -1) { digest.update(buffer, 0, read); }
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
