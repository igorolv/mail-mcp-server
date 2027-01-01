package mail.mcp.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class MailAnalyzeCommandTest {
    @TempDir Path dir;
    private final ByteArrayOutputStream output = new ByteArrayOutputStream();

    private int run(String... words) {
        return new MailAnalyzeCommand().run(words, new PrintStream(output, true, StandardCharsets.UTF_8));
    }

    @Test void printsStemsAndStopWords() {
        assertThat(run("ПИСЕМ", "договоры и", "человек")).isZero();
        assertThat(output.toString(StandardCharsets.UTF_8)).contains("писем -> пис (Snowball)",
                "договоры -> договор (Snowball)", "и -> stop word", "человек -> stop word", "RESULT: OK");
        assertThat(run()).isEqualTo(2);
        assertThat(run("--help")).isZero();
        assertThat(dir.resolve("index")).doesNotExist();
    }
}
