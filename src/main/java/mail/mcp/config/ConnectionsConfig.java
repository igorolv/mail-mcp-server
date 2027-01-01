package mail.mcp.config;

import mail.mcp.cli.MailSyncCommand;
import mail.mcp.connections.ConnectionRegistry;
import mail.mcp.connections.ConnectionsLoader;
import mail.mcp.connections.MailConnectionFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;

/**
 * Wiring of the connection registry: read once at server startup or on demand in a command.
 *
 * <p>Modeled on jdbc-mcp-server {@code config/ConnectionsConfig} @ {@code c2c4362}; there are no
 * per-connection Spring child contexts here, a connection is a plain object graph.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(MailMcpProperties.class)
public class ConnectionsConfig {

    @Bean
    public MailConnectionFactory mailConnectionFactory(MailMcpProperties properties) {
        var sync = properties.sync();
        return MailConnectionFactory.standard(sync.maxMessageSize().toBytes(), Math.toIntExact(sync.imapFetchSize().toBytes()));
    }

    @Bean(destroyMethod = "close")
    public ConnectionRegistry connectionRegistry(MailMcpProperties properties, ObjectMapper mapper,
                                                 MailConnectionFactory factory, ApplicationArguments args) {
        String[] source = args.getSourceArgs();
        boolean terminal = source.length > 0 && MailSyncCommand.MODE.equals(source[0]);
        return new ConnectionRegistry(ConnectionsLoader.load(properties, mapper, System::getenv, terminal), factory);
    }
}
