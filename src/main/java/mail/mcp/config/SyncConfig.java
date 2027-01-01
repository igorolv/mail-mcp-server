package mail.mcp.config;

import mail.mcp.connections.ConnectionRegistry;
import mail.mcp.convert.Pandoc;
import mail.mcp.embedding.EmbeddingService;
import mail.mcp.sync.SyncService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;

/** Background sync and shared embedding wiring; pandoc is checked only when a run is requested. */
@Configuration(proxyBeanMethods = false)
public class SyncConfig {
    @Bean(destroyMethod = "close")
    public EmbeddingService embeddingService(MailMcpProperties properties) {
        return properties.embeddingService();
    }

    @Bean
    public SyncService syncService(ConnectionRegistry registry, ObjectMapper mapper, EmbeddingService embeddings) {
        return new SyncService(registry, Pandoc::locate, mapper, embeddings);
    }
}
