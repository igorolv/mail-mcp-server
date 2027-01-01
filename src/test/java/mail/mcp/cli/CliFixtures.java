package mail.mcp.cli;

import mail.mcp.config.JsonConfig;
import mail.mcp.config.MailMcpProperties;
import mail.mcp.connections.ConnectionRegistry;
import mail.mcp.connections.ConnectionsLoader;
import mail.mcp.connections.MailConnectionFactory;
import org.springframework.beans.factory.ObjectFactory;
import org.springframework.util.function.SingletonSupplier;
import tools.jackson.databind.ObjectMapper;

final class CliFixtures {
    static final ObjectMapper MAPPER = new JsonConfig().mailMcpObjectMapper();

    static ObjectFactory<ConnectionRegistry> registry(MailMcpProperties properties) {
        return registry(properties, d -> { throw new AssertionError("Unexpected connection"); });
    }

    static ObjectFactory<ConnectionRegistry> registry(MailMcpProperties properties, MailConnectionFactory factory) {
        var registry = SingletonSupplier.of(() -> new ConnectionRegistry(
                ConnectionsLoader.load(properties, MAPPER, key -> "SYNTHETIC_TEST_CREDENTIAL"), factory));
        return registry::get;
    }
}
