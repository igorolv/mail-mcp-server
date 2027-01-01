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

    @Test void htmlCleanupDropsHiddenPreheadersTrackersEmptyLinksAndFillers() {
        assumeTrue(pandocAvailable());
        var pandoc = Pandoc.locate("pandoc");
        String markdown = pandoc.htmlToMarkdown("""
                <html><body>
                <div style="display: none !important;">HIDDEN_PREHEADER</div>
                <span style="visibility: hidden;">HIDDEN_SPAN</span>
                <div style="max-height: 0px; opacity: 0;">HIDDEN_OPACITY</div>
                <p>&#8199;&#65279;&#847;&zwnj;&nbsp;&nbsp;&nbsp;&nbsp;</p>
                <p><a href="https://track.example.com/click"><img src="https://track.example.com/spacer.gif" /></a></p>
                <p><a href="https://example.com/home"><img src="cid:logo123@mail" width="175" alt="Brand" /></a></p>
                <p><a href="https://example.com/order">View order</a> and <a href="#">Anchor text</a></p>
                <p>Price: 10&nbsp;RUB</p>
                <img src="http://track.example.com/open/abc123" width="1" height="1" alt="Tracker" />
                <img src="cid:banner@mail" />
                </body></html>
                """);
        assertThat(markdown)
                .contains("[Brand](https://example.com/home)", "[View order](https://example.com/order)",
                        "Anchor text", "Price: 10")
                .doesNotContain("HIDDEN_PREHEADER", "HIDDEN_SPAN", "HIDDEN_OPACITY",
                        "track.example.com", "cid:logo123", "cid:banner", "Tracker",
                        "\u200B", "\u200C", "\u034F", "\uFEFF", "\u2007", "[](");
    }

    @Test void luaFiltersUseDeterministicCachedPaths() throws Exception {
        var first = Pandoc.luaFilter("tables");
        var second = Pandoc.luaFilter("tables");
        var cleanup = Pandoc.luaFilter("html-cleanup");
        assertThat(first).isEqualTo(second).isRegularFile();
        assertThat(cleanup).isRegularFile();
        assertThat(first.getFileName().toString()).matches("tables-[0-9a-f]{12}\\.lua");
        assertThat(cleanup.getFileName().toString()).matches("html-cleanup-[0-9a-f]{12}\\.lua");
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
