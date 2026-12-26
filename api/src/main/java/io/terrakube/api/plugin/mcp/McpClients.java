package io.terrakube.api.plugin.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

@Service
@ConditionalOnProperty(name = "io.terrakube.mcp.enabled", havingValue = "true")
class McpClients {
    private static final String CLIENT = "client";

    @JsonIgnoreProperties(ignoreUnknown = true)
    record Client(@JsonProperty("client_name") String name, @JsonProperty("redirect_uris") List<String> redirects) {
        Client {
            if (name == null || name.isBlank()) name = "MCP Client";
            if (name.length() > 100 || redirects == null || redirects.isEmpty() || redirects.size() > 8)
                throw new IllegalArgumentException();
            redirects.forEach(McpClients::validateRedirect);
        }
    }

    private final McpGrants grants;
    private final Map<String,Client> trusted = new ConcurrentHashMap<>();
    private long minute;
    private int requests;

    // Fetch only operator-configured HTTPS documents at startup. No request can trigger network IO.
    McpClients(McpGrants grants, ObjectMapper mapper, @Value("${io.terrakube.mcp.metadata-urls:}") String urls)
            throws java.io.IOException, InterruptedException {
        this.grants = grants;
        if (urls.isBlank()) return;
        var http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4)).followRedirects(HttpClient.Redirect.NEVER).build();
        try (http) {
            for (String url : urls.split(",")) {
                URI uri = metadataUri(url);
                var response = http.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5)).build(),
                    HttpResponse.BodyHandlers.limiting(HttpResponse.BodyHandlers.ofByteArray(), 16384));
                if (response.statusCode() != 200) throw new IllegalArgumentException();
                var doc = mapper.readTree(response.body());
                if (!url.equals(doc.path("client_id").asText())) throw new IllegalArgumentException();
                trusted.put(url,mapper.treeToValue(doc,Client.class));
            }
        }
    }

    private static URI metadataUri(String url) throws java.net.UnknownHostException {
        URI uri = URI.create(url);
        if (!"https".equals(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null
                || uri.getFragment() != null || uri.getPath().length() < 2) throw new IllegalArgumentException();
        for (var address : java.net.InetAddress.getAllByName(uri.getHost())) {
            if (address.isLoopbackAddress() || address.isAnyLocalAddress() || address.isSiteLocalAddress()
                    || address.isLinkLocalAddress() || address.isMulticastAddress()
                    || (address.getAddress().length == 16 && (address.getAddress()[0] & 0xfe) == 0xfc))
                throw new IllegalArgumentException();
        }
        return uri;
    }

    boolean hasMetadata() { return !trusted.isEmpty(); }

    static void validateRedirect(String address) {
        URI uri = URI.create(address);
        boolean loopback = Set.of("localhost","127.0.0.1","[::1]").contains(Objects.toString(uri.getHost(),""));
        if (uri.getHost() == null || uri.getRawFragment() != null || uri.getRawUserInfo() != null
                || uri.getRawQuery() != null || uri.getPort() > 65535 || uri.getPort() == 0
                || !("https".equals(uri.getScheme()) || (loopback && "http".equals(uri.getScheme()) && uri.getPort() > 0))) {
            throw new IllegalArgumentException();
        }
    }

    synchronized void throttle() {
        long current = McpGrants.now()/60;
        if (current != minute) {
            minute = current;
            requests = 0;
        }
        if (++requests > 60) throw new IllegalArgumentException();
    }

    synchronized String register(Client client) {
        throttle();
        if (!grants.capacity(CLIENT,1000)) throw new IllegalArgumentException();
        return grants.save(CLIENT,client,McpGrants.now()+86400*30);
    }

    Client resolve(String id) {
        return trusted.containsKey(id) ? trusted.get(id) : grants.get(CLIENT,id,Client.class);
    }
}
