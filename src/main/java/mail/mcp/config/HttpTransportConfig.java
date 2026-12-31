package mail.mcp.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.server.autoconfigure.ServerProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;

/**
 * Applies the same checks to both protocol revisions and all HTTP routes.
 * Adapted from jdbc-mcp-server config/HttpTransportConfig at c3f975b.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@EnableConfigurationProperties(HttpTransportConfig.HttpProperties.class)
public class HttpTransportConfig {

    @ConfigurationProperties("mail-mcp.http")
    public record HttpProperties(String token, List<String> allowedHosts, List<String> allowedOrigins) { }

    @Bean
    FilterRegistrationBean<GuardFilter> httpRequestGuardFilter(HttpProperties properties, ServerProperties server) {
        var guard = new HttpRequestGuard(server.getAddress(), properties.token(),
                properties.allowedHosts(), properties.allowedOrigins());
        var registration = new FilterRegistrationBean<>(new GuardFilter(guard));
        registration.addUrlPatterns("/*");
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE);
        return registration;
    }

    static final class GuardFilter extends OncePerRequestFilter {
        private final HttpRequestGuard guard;

        GuardFilter(HttpRequestGuard guard) {
            this.guard = guard;
        }

        @Override
        protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            if (multiple(request, "Host") || !guard.hostAllowed(request.getHeader("Host"))
                    || multiple(request, "Origin") || !guard.originAllowed(request.getHeader("Origin"))) {
                response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            } else if (multiple(request, "Authorization") || !guard.authorized(request.getHeader("Authorization"))) {
                response.setHeader("WWW-Authenticate", "Bearer");
                response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            } else {
                chain.doFilter(request, response);
            }
        }

        private static boolean multiple(HttpServletRequest request, String name) {
            var headers = request.getHeaders(name);
            if (!headers.hasMoreElements()) {
                return false;
            }
            headers.nextElement();
            return headers.hasMoreElements();
        }
    }
}
