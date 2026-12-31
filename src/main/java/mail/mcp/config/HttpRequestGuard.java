package mail.mcp.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Checks the request authority, browser origin and optional bearer token before MCP dispatch.
 * Adapted from jdbc-mcp-server config/HttpRequestGuard at c3f975b.
 */
final class HttpRequestGuard {
    private static final Logger log = LoggerFactory.getLogger(HttpRequestGuard.class);
    private static final Set<String> LOCAL = Set.of("localhost", "127.0.0.1", "[::1]");
    private final String boundHost;
    private final byte[] token;
    private final List<String> hosts;
    private final List<String> origins;

    HttpRequestGuard(InetAddress address, String token, List<String> hosts, List<String> origins) {
        this.token = token == null || token.isBlank() ? null : token.strip().getBytes(StandardCharsets.UTF_8);
        if ((address == null || !address.isLoopbackAddress()) && this.token == null) {
            log.warn("HTTP listens outside loopback without MAIL_MCP_HTTP_TOKEN. "
                    + "Anyone who can reach the endpoint can read every configured mailbox and start sync.");
        }
        String ip = address == null || address.isAnyLocalAddress() ? "" : address.getHostAddress();
        this.boundHost = ip.contains(":") ? "[" + ip + "]" : ip;
        this.hosts = hosts == null ? List.of() : hosts;
        this.origins = origins == null ? List.of() : origins;
    }

    boolean hostAllowed(String host) {
        if (host == null) {
            return false;
        }
        URI uri = authority("http://" + host);
        if (uri == null) {
            return false;
        }
        String name = uri.getHost();
        return LOCAL.contains(name) || name.equals(boundHost) || hosts.stream().anyMatch(name::equalsIgnoreCase);
    }

    boolean originAllowed(String origin) {
        if (origin == null) {
            return true;
        }
        URI uri = authority(origin);
        return uri != null && (LOCAL.contains(uri.getHost()) || origins.stream().anyMatch(origin::equalsIgnoreCase));
    }

    private static URI authority(String value) {
        try {
            URI uri = URI.create(value.toLowerCase(Locale.ROOT));
            if (!("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))
                    || uri.getHost() == null || uri.getRawUserInfo() != null || !uri.getRawPath().isEmpty()
                    || uri.getRawQuery() != null || uri.getRawFragment() != null
                    || value.endsWith(":") || uri.getPort() > 65535) {
                return null;
            }
            return uri;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    boolean authorized(String authorization) {
        if (token == null) {
            return true;
        }
        if (authorization == null || !authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return false;
        }
        return MessageDigest.isEqual(token, authorization.substring(7).strip().getBytes(StandardCharsets.UTF_8));
    }
}
