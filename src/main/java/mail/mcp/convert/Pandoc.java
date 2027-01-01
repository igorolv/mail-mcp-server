package mail.mcp.convert;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;

/** A sandboxed pandoc process per document conversion; no timeout or retries. */
public final class Pandoc {
    public static final String NOT_FOUND = "pandoc not found; check PATH or mail-mcp.conversion.pandoc-executable";
    private static final String FILTER_RESOURCE = "/pandoc/mail-markdown.lua";
    private static final Object FILTER_LOCK = new Object();
    private static Path filterFile;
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

    private static Path luaFilter() throws IOException {
        synchronized (FILTER_LOCK) {
            if (filterFile != null && Files.isRegularFile(filterFile)) { return filterFile; }
            Path temp = Files.createTempFile("mail-mcp-pandoc-", ".lua");
            temp.toFile().deleteOnExit();
            try (var in = Pandoc.class.getResourceAsStream(FILTER_RESOURCE)) {
                if (in == null) { throw new IOException("Missing resource " + FILTER_RESOURCE); }
                Files.copy(in, temp, StandardCopyOption.REPLACE_EXISTING);
            }
            filterFile = temp;
            return temp;
        }
    }

    private String convert(String text, Path file, String format) {
        try {
            String inputFormat = "html".equals(format) ? "html-native_divs-native_spans" : format;
            var command = new ArrayList<>(List.of(executable, "--sandbox", "-f", inputFormat, "-t", "gfm-raw_html",
                    "--lua-filter=" + luaFilter().toAbsolutePath(), "--wrap=none", "--eol=lf"));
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
