package mail.mcp.config;

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.util.Locale;
import java.util.Map;

/**
 * Select one transport independently of the MCP revision, after application.yml is loaded.
 * Adapted from jdbc-mcp-server config/TransportSettings at c3f975b.
 */
public final class TransportSettings implements EnvironmentPostProcessor, Ordered {

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        String transport = environment.getProperty("mail-mcp.transport", "stdio").strip().toLowerCase(Locale.ROOT);
        boolean http = switch (transport) {
            case "", "stdio" -> false;
            case "http" -> environment.getProperty("spring.ai.mcp.server.enabled", Boolean.class, true);
            default -> throw new IllegalStateException("MAIL_MCP_TRANSPORT must be stdio or http");
        };
        environment.getPropertySources().addFirst(new MapPropertySource("mail-mcp-transport", Map.of(
                "spring.main.web-application-type", http ? "servlet" : "none",
                "spring.ai.mcp.server.stdio", !http)));
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }
}
