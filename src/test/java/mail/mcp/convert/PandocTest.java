package mail.mcp.convert;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

public class PandocTest {
    @TempDir Path temp;

    public static boolean pandocAvailable() {
        try { Pandoc.locate("pandoc"); return true; }
        catch (PandocException e) { return false; }
    }

    @Test void htmlBecomesMarkdownWithoutStylesOrScripts() {
        assumeTrue(pandocAvailable());
        assertThat(Pandoc.locate("pandoc").htmlToMarkdown("""
                <html><head><style>PRIVATE_STYLE</style></head><body>
                <h1>Привет</h1><p><strong>Bold</strong></p><script>PRIVATE_SCRIPT</script></body></html>
                """))
                .contains("# Привет", "**Bold**").doesNotContain("PRIVATE_STYLE", "PRIVATE_SCRIPT", "\r");
    }

    @Test void emailLayoutTablesUnwrapWhileDataTablesStayMarkdown() {
        assumeTrue(pandocAvailable());
        var pandoc = Pandoc.locate("pandoc");
        String markdown = pandoc.htmlToMarkdown("""
                <html><body>
                <div role="article" lang="en">
                <table style="font-family: Roboto, sans-serif; width: 100%;" role="presentation">
                  <tr><td style="padding: 16px;">
                    <table style="width: 600px;">
                      <tr><td>
                        <h1>Order</h1>
                        <p>Payment confirmed.</p>
                        <table style="width:100%">
                          <tr><td>Merchant</td><td style="text-align:right;">Shop A</td></tr>
                          <tr><td>Amount</td><td style="text-align:right;">517.59 RUB</td></tr>
                        </table>
                        <table><tr><td>Line 1<br>Line 2</td><td>Note</td></tr></table>
                        <table><tr><td colspan="2">Merged</td></tr><tr><td>K</td><td>V</td></tr></table>
                      </td></tr>
                    </table>
                  </td></tr>
                </table>
                </div>
                </body></html>
                """);
        assertThat(markdown)
                .contains("# Order", "Payment confirmed.", "| Merchant", "Shop A |", "| Amount", "517.59 RUB |",
                        "Line 1", "Line 2", "Note", "Merged", "K", "V")
                .doesNotContain("<table", "<td", "<div", "style=", "[TABLE]");
        assertThat(pandoc.toMarkdown("Name,Price\nApple,10\n", "csv"))
                .contains("| Name", "| Apple").doesNotContain("<table", "[TABLE]");
    }

    @Test void sandboxRefusesLocalFiles() throws Exception {
        assumeTrue(pandocAvailable());
        var file = temp.resolve("private.txt");
        Files.writeString(file, "SYNTHETIC_LOCAL_FILE_CONTENT");
        assertThat(Pandoc.locate("pandoc").htmlToMarkdown("<p>Visible</p><img src=\"" + file.toUri() + "\">"))
                .contains("Visible").doesNotContain("SYNTHETIC_LOCAL_FILE_CONTENT");
    }

    @Test void missingExecutableIsReported() {
        assertThatThrownBy(() -> new Pandoc("nonexistent-pandoc-it05").htmlToMarkdown("<p>private</p>"))
                .isInstanceOf(PandocException.class).hasMessage("pandoc I/O failed").hasNoCause();
    }
}
