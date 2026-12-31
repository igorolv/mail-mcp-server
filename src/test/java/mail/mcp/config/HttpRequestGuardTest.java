package mail.mcp.config;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.net.InetAddress;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class HttpRequestGuardTest {
    private final HttpRequestGuard local = new HttpRequestGuard(InetAddress.getLoopbackAddress(), "", null, null);

    @Test
    void warnsOncePerUnprotectedNonLoopbackBindingWithoutBlockingStartup() throws Exception {
        var logger = (Logger) LoggerFactory.getLogger(HttpRequestGuard.class);
        var logs = new ListAppender<ILoggingEvent>();
        logs.start();
        logger.addAppender(logs);
        try {
            assertThat(new HttpRequestGuard(InetAddress.getLoopbackAddress(), "", null, null)
                    .authorized(null)).isTrue();
            assertThat(new HttpRequestGuard(InetAddress.getByName("192.0.2.1"), "synthetic", null, null)
                    .authorized(null)).isFalse();
            assertThat(logs.list).isEmpty();
            for (String address : List.of("0.0.0.0", "::", "192.0.2.1")) {
                var guard = new HttpRequestGuard(InetAddress.getByName(address), " ", null, null);
                assertThat(guard.authorized(null)).isTrue();
            }
            assertThat(new HttpRequestGuard(null, null, null, null).authorized(null)).isTrue();
            assertThat(logs.list).hasSize(4).allSatisfy(event -> {
                assertThat(event.getLevel()).isEqualTo(Level.WARN);
                assertThat(event.getFormattedMessage()).contains("MAIL_MCP_HTTP_TOKEN");
            });
        } finally {
            logger.detachAppender(logs);
            logs.stop();
        }
    }

    @Test
    void rejectsForeignAndMalformedAuthorities() {
        assertThat(local.hostAllowed(null)).isFalse();
        assertThat(local.originAllowed(null)).isTrue();
        for (String host : List.of("127.0.0.1:8091", "LOCALHOST", "[::1]:8091")) {
            assertThat(local.hostAllowed(host)).isTrue();
            assertThat(local.originAllowed("http://" + host)).isTrue();
        }
        for (String host : List.of("", "example.com", "localhost.example.com", "example.com@localhost",
                "localhost:bad", "localhost:65536", "localhost/path", "[::1]extra", "localhost#x", "localhost?x")) {
            assertThat(local.hostAllowed(host)).as(host).isFalse();
            assertThat(local.originAllowed("https://" + host)).as(host).isFalse();
        }
        assertThat(local.originAllowed("null")).isFalse();
        assertThat(local.originAllowed("file://localhost")).isFalse();
    }

    @Test
    void tokenAndExplicitAllowListsAreIndependent() throws Exception {
        var guard = new HttpRequestGuard(InetAddress.getByName("192.0.2.1"), "synthetic",
                List.of("mail.example.com"), List.of("https://example.com:8443"));
        assertThat(guard.hostAllowed("192.0.2.1:8091")).isTrue();
        assertThat(guard.hostAllowed("MAIL.example.com:443")).isTrue();
        assertThat(guard.hostAllowed("example.com")).isFalse();
        assertThat(guard.originAllowed("https://example.com:8443")).isTrue();
        assertThat(guard.originAllowed("https://example.com")).isFalse();
        assertThat(guard.authorized(null)).isFalse();
        assertThat(guard.authorized("Basic synthetic")).isFalse();
        assertThat(guard.authorized("Bearer SYNTHETIC")).isFalse();
        assertThat(guard.authorized("bearer synthetic")).isTrue();
    }
}
