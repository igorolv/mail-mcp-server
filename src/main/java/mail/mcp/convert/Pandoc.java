package mail.mcp.convert;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** A sandboxed pandoc process per document conversion; no timeout or retries. */
public final class Pandoc {
    public static final String NOT_FOUND = "pandoc not found; check PATH or mail-mcp.conversion.pandoc-executable";
    private static final String HTML_CLEANUP_FILTER = "html-cleanup";
    private static final String TABLES_FILTER = "tables";
    private static final Path FILTER_CACHE_DIR = Path.of(
            System.getProperty("java.io.tmpdir"), "mail-mcp-server", "pandoc");
    private static final Map<String, Path> FILTER_PATHS = new ConcurrentHashMap<>();
    private final String executable;

    public Pandoc(String executable) { this.executable = executable; }

    /** Checks the configured pandoc executable before any sync work starts. */
    public static Pandoc locate(String executable) {
        try {
            var process = new ProcessBuilder(executable, "--version")
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            process.getOutputStream().close();
            if (process.waitFor() == 0) { return new Pandoc(executable); }
        } catch (IOException e) { /* fixed message below */ }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        throw new PandocException(NOT_FOUND);
    }

    public String htmlToMarkdown(String html) { return toMarkdown(html, "html"); }

    public String toMarkdown(String text, String format) { return convert(text, null, format); }

    public String toMarkdown(Path file, String format) { return convert(null, file, format); }

    static Path luaFilter(String name) throws IOException {
        Path cached = FILTER_PATHS.get(name);
        if (cached != null && Files.isRegularFile(cached)) { return cached; }
        String resource = "/pandoc/" + name + ".lua";
        byte[] bytes;
        try (var in = Pandoc.class.getResourceAsStream(resource)) {
            if (in == null) { throw new IOException("Missing resource " + resource); }
            bytes = in.readAllBytes();
        }
        String hash = sha256Prefix(bytes);
        Path target = FILTER_CACHE_DIR.resolve(name + "-" + hash + ".lua");
        if (!Files.isRegularFile(target) || Files.size(target) != bytes.length) {
            Files.createDirectories(FILTER_CACHE_DIR);
            Path temp = Files.createTempFile(FILTER_CACHE_DIR, "." + name + "-", ".tmp");
            try {
                Files.write(temp, bytes);
                try {
                    Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(temp);
            }
        }
        FILTER_PATHS.put(name, target);
        return target;
    }

    private static String sha256Prefix(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            return HexFormat.of().formatHex(digest, 0, 6);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private String convert(String text, Path file, String format) {
        try {
            var command = new ArrayList<>(List.of(executable, "--sandbox", "-f", format, "-t", "gfm-raw_html"));
            if ("html".equals(format)) {
                command.add("--lua-filter=" + luaFilter(HTML_CLEANUP_FILTER).toAbsolutePath());
            }
            command.add("--lua-filter=" + luaFilter(TABLES_FILTER).toAbsolutePath());
            command.add("--wrap=none");
            command.add("--eol=lf");
            if (file != null) { command.add(file.toAbsolutePath().toString()); }
            var process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            IOException writeFailure = null;
            try (var input = process.getOutputStream()) {
                if (text != null) { input.write(text.getBytes(StandardCharsets.UTF_8)); }
            }
            catch (IOException e) { writeFailure = e; }
            String output;
            try (var stream = process.getInputStream()) {
                output = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            }
            int exit = process.waitFor();
            if (exit != 0) { throw new PandocException("pandoc failed with exit code " + exit); }
            if (writeFailure != null) { throw new PandocException("pandoc I/O failed"); }
            return output;
        } catch (IOException e) { throw new PandocException("pandoc I/O failed"); }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new PandocException("pandoc interrupted");
        }
    }
}
