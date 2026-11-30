package com.peoplemind.ai.common.web;

import com.peoplemind.ai.common.config.PeopleMindProperties;
import jakarta.servlet.http.HttpServletRequest;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Clock;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * Resolves the client IP for rate limiting and audit. {@code X-Forwarded-For} is honoured only when the direct
 * peer is one of the configured trusted proxies (the Nginx {@code frontend} container, which overwrites the header
 * with {@code $remote_addr}); otherwise a caller could spoof the header to evade login rate limits.
 */
@Component
public class ClientIpResolver {

    private final List<String> trustedHosts;
    private final Clock clock;
    private volatile Set<String> trustedAddresses = Set.of();
    private volatile Instant resolvedAt = Instant.EPOCH;

    public ClientIpResolver(PeopleMindProperties props, Clock clock) {
        List<String> hosts = props.security().trustedProxyHosts();
        this.trustedHosts = hosts == null ? List.of() : hosts.stream().filter(h -> h != null && !h.isBlank()).toList();
        this.clock = clock;
    }

    public String resolve(HttpServletRequest request) {
        String remote = request.getRemoteAddr();
        if (remote != null && trusted().contains(remote)) {
            String forwarded = request.getHeader("X-Forwarded-For");
            if (forwarded != null && !forwarded.isBlank()) {
                String[] parts = forwarded.split(",");
                String last = parts[parts.length - 1].trim();
                if (last.matches("[0-9a-fA-F:.]{2,45}")) {
                    return last;
                }
            }
        }
        return remote == null ? "unknown" : remote;
    }

    private Set<String> trusted() {
        Instant now = clock.instant();
        if (now.isAfter(resolvedAt.plusSeconds(30))) {
            Set<String> addresses = new HashSet<>();
            for (String host : trustedHosts) {
                try {
                    for (InetAddress a : InetAddress.getAllByName(host)) {
                        addresses.add(a.getHostAddress());
                    }
                } catch (UnknownHostException ignored) {
                    // host not present (e.g. tests without the proxy): it simply is not trusted
                }
            }
            trustedAddresses = Set.copyOf(addresses);
            resolvedAt = now;
        }
        return trustedAddresses;
    }
}
