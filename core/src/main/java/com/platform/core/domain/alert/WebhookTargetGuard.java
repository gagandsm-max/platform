package com.platform.core.domain.alert;

import com.platform.core.domain.DomainException;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Rejects webhook targets that can reach this server or a local-only address.
 * Customer webhook hosts on other machines remain allowed.
 */
@Component
public class WebhookTargetGuard {

    @FunctionalInterface
    public interface HostResolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    private final HostResolver resolver;
    private final Set<InetAddress> localAddresses;

    public WebhookTargetGuard() {
        this(InetAddress::getAllByName, localAddresses());
    }

    WebhookTargetGuard(HostResolver resolver, Set<InetAddress> localAddresses) {
        this.resolver = resolver;
        this.localAddresses = Set.copyOf(localAddresses);
    }

    public URI requireAllowed(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank() || rawUrl.length() > 1024) {
            throw blocked();
        }
        URI uri;
        try {
            uri = URI.create(rawUrl.trim());
        } catch (IllegalArgumentException ex) {
            throw blocked();
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw blocked();
        }
        if (uri.getRawUserInfo() != null || uri.getHost() == null || uri.getHost().isBlank()) {
            throw blocked();
        }
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        if (host.equals("localhost") || host.endsWith(".localhost")) {
            throw blocked();
        }
        InetAddress[] resolved;
        try {
            resolved = resolver.resolve(uri.getHost());
        } catch (UnknownHostException ex) {
            throw blocked();
        }
        if (resolved == null || resolved.length == 0) {
            throw blocked();
        }
        for (InetAddress address : resolved) {
            if (blockedAddress(address)) {
                throw blocked();
            }
        }
        return uri;
    }

    private boolean blockedAddress(InetAddress address) {
        return address.isAnyLocalAddress()
                || address.isLoopbackAddress()
                || address.isLinkLocalAddress()
                || address.isMulticastAddress()
                || localAddresses.contains(address);
    }

    private static DomainException blocked() {
        return new DomainException("WEBHOOK_TARGET_BLOCKED", "Webhook target is not allowed");
    }

    static Set<InetAddress> localAddresses() {
        Set<InetAddress> found = new HashSet<>();
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            if (interfaces == null) {
                return found;
            }
            while (interfaces.hasMoreElements()) {
                Enumeration<InetAddress> addresses = interfaces.nextElement().getInetAddresses();
                while (addresses.hasMoreElements()) {
                    found.add(addresses.nextElement());
                }
            }
        } catch (Exception ignored) {
            // Loopback and link-local checks still apply when local interfaces cannot be listed.
        }
        return found;
    }
}
