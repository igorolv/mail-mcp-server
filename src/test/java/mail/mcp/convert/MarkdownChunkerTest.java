package mail.mcp.convert;

import mail.mcp.TestSettings;
import mail.mcp.model.MailChunk;
import org.junit.jupiter.api.Test;

import java.util.stream.Collectors;

import static mail.mcp.TestSettings.CHUNK_SIZE;
import static org.assertj.core.api.Assertions.assertThat;

class MarkdownChunkerTest {
    @Test void keepsShortSourcesWhole() {
        String text = "# Title\n## One\nA\n## Two\nB";
        for (String source : new String[]{text, text + "x".repeat(CHUNK_SIZE - text.length())}) {
            assertThat(MarkdownChunker.split(null, source, CHUNK_SIZE)).containsExactly(new MailChunk(null, 0, null, source));
        }
        assertThat(MarkdownChunker.split(null, " \r\n ", CHUNK_SIZE)).isEmpty();
        assertThat(MarkdownChunker.split("a", null, CHUNK_SIZE)).isEmpty();
    }

    @Test void splitsLongSourcesWithoutLosingText() {
        String intro = "Intro\r\n";
        String section = "## One\n### Deeper\n~~~~\n## Code\n~~~~\n";
        String rows = "| alpha | beta |\r\n".repeat(2000);
        String text = intro + "# Guide\n" + section + "## Table\n" + rows
                + "## Last\n\n" + "x".repeat(CHUNK_SIZE - 1) + "😀" + " word".repeat(5000);
        var chunks = MarkdownChunker.split("a", text, CHUNK_SIZE);
        assertThat(chunks.stream().map(MailChunk::text).collect(Collectors.joining())).isEqualTo(text);
        assertThat(chunks.getFirst().text()).isEqualTo(intro);
        assertThat(chunks.get(2)).isEqualTo(new MailChunk("a", 2, "Guide › One", section));
        for (int i = 0; i < chunks.size(); i++) {
            var c = chunks.get(i);
            assertThat(c.ordinal()).isEqualTo(i);
            assertThat(c.text()).isNotEmpty().hasSizeLessThanOrEqualTo(CHUNK_SIZE);
            assertThat(Character.isLowSurrogate(c.text().charAt(0))).isFalse();
            if ("Guide › Table".equals(c.breadcrumb())) { assertThat(c.text()).endsWith("|\r\n"); }
        }
        assertThat(MarkdownChunker.split(null, "a\n\nb\nc " + "x".repeat(CHUNK_SIZE), CHUNK_SIZE).getFirst().text()).isEqualTo("a\n\n");
    }

    @Test void smallCustomLimitPreservesSurrogatePairs() {
        var chunks = MarkdownChunker.split(null, "a😀bc", 2);
        assertThat(chunks).extracting(chunk -> chunk.text()).containsExactly("a", "😀", "bc");
    }
}
