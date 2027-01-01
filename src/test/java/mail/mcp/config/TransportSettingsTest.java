package mail.mcp.config;

import mail.mcp.cli.MailAnalyzeCommand;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TransportSettingsTest {
    private final MockEnvironment env = new MockEnvironment();

    private void apply(boolean http) {
        new TransportSettings().postProcessEnvironment(env, new SpringApplication());
        assertThat(env.getProperty("spring.main.web-application-type")).isEqualTo(http ? "servlet" : "none");
        assertThat(env.getProperty("spring.ai.mcp.server.stdio", Boolean.class)).isEqualTo(!http);
    }

    @Test
    void stdioByDefaultEvenWithWebMvcOnClasspath() {
        env.setProperty("spring.main.web-application-type", "servlet");
        apply(false);
    }

    @Test
    void selectsHttpWithoutForcingAProtocol() {
        env.setProperty("mail-mcp.transport", " HTTP ");
        env.setProperty("spring.ai.mcp.server.protocol", "STREAMABLE");
        apply(true);
        assertThat(env.getProperty("spring.ai.mcp.server.protocol")).isEqualTo("STREAMABLE");
    }

    @Test
    void disabledServerDoesNotStartWebMvc() {
        env.setProperty("mail-mcp.transport", "http");
        env.setProperty("spring.ai.mcp.server.enabled", "false");
        apply(false);
    }

    @Test
    void cliDisablesBothTransportsEvenWithExplicitServerSettings() {
        env.setProperty("mail-mcp.transport", "http");
        env.setProperty("spring.ai.mcp.server.enabled", "true");
        env.setProperty("spring.main.web-application-type", "servlet");
        new TransportSettings().postProcessEnvironment(env, new SpringApplication(MailAnalyzeCommand.class));
        assertThat(env.getProperty("spring.ai.mcp.server.enabled", Boolean.class)).isFalse();
        assertThat(env.getProperty("spring.main.web-application-type")).isEqualTo("none");
    }

    @Test
    void rejectsUnknownTransport() {
        env.setProperty("mail-mcp.transport", "other");
        assertThatThrownBy(() -> apply(false)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("MAIL_MCP_TRANSPORT");
    }
}
