package mail.mcp.config;

import mail.mcp.connections.ConnectionRegistry;
import mail.mcp.convert.Pandoc;
import mail.mcp.embedding.EmbeddingService;
import mail.mcp.sync.SyncService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;

import java.util.function.Supplier;

/** Background sync and shared embedding wiring; pandoc is checked only when a run is requested. */
@Configuration(proxyBeanMethods = false)
public class SyncConfig {
    @Bean(destroyMethod = "close")
    public EmbeddingService embeddingService(MailMcpProperties properties) {
        return properties.embeddingService();
    }

    @Bean
    public Supplier<Pandoc> pandocLocator() {
        return Pandoc::locate;
    }

    @Bean
    public SyncService syncService(ConnectionRegistry registry, ObjectMapper mapper,
                                   EmbeddingService embeddings, Supplier<Pandoc> pandocLocator) {
        return new SyncService(registry, pandocLocator, mapper, embeddings);
    }
}
