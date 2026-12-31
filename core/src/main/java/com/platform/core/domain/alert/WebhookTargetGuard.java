package com.platform.core.domain.alert;

import com.platform.core.domain.DomainException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Unified egress guard for tenant webhook and SMTP notification destinations.
 * Resolves the target once, checks every address, pins the chosen IP for connect,
 * unconditionally refuses loopback/link-local/gateway/Platform-service targets,
 * and allows customer private ranges only via installer-configured CIDRs.
 */
@Component
public class WebhookTargetGuard {

    @FunctionalInterface
    public interface HostResolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    public record PinnedWebhook(URI uri, InetAddress address, int port) {
    }

    public record PinnedSmtp(String host, int port, InetAddress address) {
    }

    record CidrBlock(byte[] network, int prefixBits) {
        static CidrBlock parse(String raw) {
            String trimmed = raw == null ? "" : raw.trim();
            if (trimmed.isEmpty()) {
                throw new IllegalArgumentException("CIDR entry cannot be blank");
            }
            int slash = trimmed.indexOf('/');
            String addrPart = slash >= 0 ? trimmed.substring(0, slash).trim() : trimmed;
            if (!isIpLiteral(addrPart)) {
                throw new IllegalArgumentException("Allowed internal target must be an IP or CIDR literal: " + trimmed);
            }
            InetAddress parsed;
            try {
                parsed = normalizeAddress(InetAddress.getByName(unbracket(addrPart)));
            } catch (UnknownHostException ex) {
                throw new IllegalArgumentException("Invalid IP in CIDR: " + trimmed, ex);
            }
            byte[] bytes = parsed.getAddress();
            int maxBits = bytes.length * 8;
            int prefix = maxBits;
            if (slash >= 0) {
                String prefixPart = trimmed.substring(slash + 1).trim();
                try {
                    prefix = Integer.parseInt(prefixPart);
                } catch (NumberFormatException ex) {
                    throw new IllegalArgumentException("Invalid CIDR prefix: " + trimmed, ex);
                }
                if (prefix < 0 || prefix > maxBits) {
                    throw new IllegalArgumentException("CIDR prefix out of range: " + trimmed);
                }
            }
            return new CidrBlock(maskBytes(bytes, prefix), prefix);
        }

        static CidrBlock fromInterface(InetAddress addr, short prefixLength) {
            InetAddress normalized = normalizeAddress(addr);
            byte[] bytes = normalized.getAddress();
            int maxBits = bytes.length * 8;
            int prefix = Math.max(0, Math.min(prefixLength, maxBits));
            return new CidrBlock(maskBytes(bytes, prefix), prefix);
        }

        boolean matches(InetAddress candidate) {
            byte[] target = normalizeAddress(candidate).getAddress();
            if (target.length != network.length) {
                return false;
            }
            int fullBytes = prefixBits / 8;
            for (int i = 0; i < fullBytes; i++) {
                if (target[i] != network[i]) {
                    return false;
                }
            }
            int remBits = prefixBits % 8;
            if (remBits == 0) {
                return true;
            }
            int mask = (0xFF << (8 - remBits)) & 0xFF;
            return (target[fullBytes] & mask) == (network[fullBytes] & mask);
        }

        private static byte[] maskBytes(byte[] bytes, int prefixBits) {
            byte[] masked = Arrays.copyOf(bytes, bytes.length);
            int fullBytes = prefixBits / 8;
            int remBits = prefixBits % 8;
            if (fullBytes < masked.length) {
                if (remBits > 0) {
                    int mask = (0xFF << (8 - remBits)) & 0xFF;
                    masked[fullBytes] = (byte) (masked[fullBytes] & mask);
                    fullBytes++;
                }
                Arrays.fill(masked, fullBytes, masked.length, (byte) 0);
            }
            return masked;
        }
    }

    private static final Set<String> PLATFORM_SERVICE_HOSTS = Set.of(
            "localhost",
            "host.docker.internal",
            "gateway.docker.internal",
            "core",
            "core-standby",
            "postgres",
            "clickhouse",
            "clickhouse-migrate",
            "kafka",
            "valkey",
            "ui",
            "keycloak",
            "sensor",
            "sensor-net",
            "sensor-infra",
            "sensor-net-02",
            "analytics",
            "simulator",
            "sim-snmp-01",
            "sim-ssh-01",
            "sim-icmp-01",
            "sim-icmp-02",
            "sim-icmp-03"
    );

    private final HostResolver resolver;
    private final Set<InetAddress> localAddresses;
    private final List<CidrBlock> ownServiceSubnets;
    private final Set<InetAddress> gatewayAddresses;
    private final List<CidrBlock> allowedInternalSubnets;

    public WebhookTargetGuard() {
        this("");
    }

    @Autowired
    public WebhookTargetGuard(@Value("${platform.alert-notify.allowed-internal-cidrs:}") String allowedInternalCidrs) {
        this(
                InetAddress::getAllByName,
                detectNetworkInterfaces(),
                detectRouteGateways(),
                parseCidrs(allowedInternalCidrs)
        );
    }

    private WebhookTargetGuard(
            HostResolver resolver,
            NetworkSnapshot snapshot,
            Set<InetAddress> routeGateways,
            List<CidrBlock> allowedInternalSubnets
    ) {
        this.resolver = resolver;
        this.localAddresses = snapshot.localAddresses();
        this.ownServiceSubnets = snapshot.ownServiceSubnets();
        Set<InetAddress> gateways = new HashSet<>(routeGateways);
        for (CidrBlock subnet : snapshot.ownServiceSubnets()) {
            InetAddress firstHost = firstHostOfIpv4(subnet);
            if (firstHost != null) {
                gateways.add(firstHost);
            }
        }
        this.gatewayAddresses = Set.copyOf(gateways);
        this.allowedInternalSubnets = List.copyOf(allowedInternalSubnets);
    }

    WebhookTargetGuard(HostResolver resolver, Set<InetAddress> localAddresses) {
        this(resolver, localAddresses, List.of(), Set.of(), List.of());
    }

    WebhookTargetGuard(
            HostResolver resolver,
            Set<InetAddress> localAddresses,
            List<CidrBlock> ownServiceSubnets,
            Set<InetAddress> gatewayAddresses,
            List<CidrBlock> allowedInternalSubnets
    ) {
        this.resolver = resolver;
        Set<InetAddress> normalizedLocals = new HashSet<>();
        for (InetAddress addr : localAddresses) {
            normalizedLocals.add(normalizeAddress(addr));
        }
        this.localAddresses = Set.copyOf(normalizedLocals);
        this.ownServiceSubnets = List.copyOf(ownServiceSubnets);
        Set<InetAddress> normalizedGateways = new HashSet<>();
        for (InetAddress gw : gatewayAddresses) {
            normalizedGateways.add(normalizeAddress(gw));
        }
        this.gatewayAddresses = Set.copyOf(normalizedGateways);
        this.allowedInternalSubnets = List.copyOf(allowedInternalSubnets);
    }

    public URI requireAllowed(String rawUrl) {
        return resolveAndCheckWebhook(rawUrl).uri();
    }

    public PinnedWebhook resolveAndCheckWebhook(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank() || rawUrl.length() > 1024) {
            throw webhookBlocked();
        }
        URI uri;
        try {
            uri = URI.create(rawUrl.trim());
        } catch (IllegalArgumentException ex) {
            throw webhookBlocked();
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            throw webhookBlocked();
        }
        if (uri.getRawUserInfo() != null || uri.getHost() == null || uri.getHost().isBlank()) {
            throw webhookBlocked();
        }
        int port = uri.getPort();
        if (port == -1) {
            port = scheme.equals("https") ? 443 : 80;
        } else if (port < 1 || port > 65535) {
            throw webhookBlocked();
        }
        InetAddress pinned = resolveAndCheckHost(uri.getHost(), true);
        return new PinnedWebhook(uri, pinned, port);
    }

    public void requireAllowedSmtp(String host, int port) {
        resolveAndCheckSmtp(host, port);
    }

    public PinnedSmtp resolveAndCheckSmtp(String host, int port) {
        if (host == null || host.isBlank() || host.length() > 255
                || host.indexOf('\r') >= 0 || host.indexOf('\n') >= 0
                || port < 1 || port > 65535) {
            throw smtpBlocked();
        }
        String trimmed = host.trim();
        for (int i = 0; i < trimmed.length(); i++) {
            if (Character.isWhitespace(trimmed.charAt(i))) {
                throw smtpBlocked();
            }
        }
        InetAddress pinned = resolveAndCheckHost(trimmed, false);
        return new PinnedSmtp(unbracket(trimmed), port, pinned);
    }

    private InetAddress resolveAndCheckHost(String rawHost, boolean webhook) {
        String host = normalizeHost(rawHost);
        if (host.isEmpty() || isForbiddenHostname(host)) {
            throw blocked(webhook);
        }
        InetAddress[] resolved;
        try {
            if (isIpLiteral(rawHost.trim())) {
                resolved = InetAddress.getAllByName(unbracket(rawHost.trim()));
            } else {
                resolved = resolver.resolve(unbracket(rawHost.trim()));
            }
        } catch (UnknownHostException ex) {
            throw blocked(webhook);
        }
        if (resolved == null || resolved.length == 0) {
            throw blocked(webhook);
        }
        InetAddress preferred = null;
        for (InetAddress rawAddr : resolved) {
            InetAddress address = normalizeAddress(rawAddr);
            if (isBlockedAddress(address)) {
                throw blocked(webhook);
            }
            if (preferred == null || (preferred instanceof Inet6Address && address instanceof Inet4Address)) {
                preferred = address;
            }
        }
        return normalizeAddress(preferred);
    }

    private boolean isBlockedAddress(InetAddress raw) {
        InetAddress address = normalizeAddress(raw);
        if (address.isAnyLocalAddress()
                || address.isLoopbackAddress()
                || address.isLinkLocalAddress()
                || address.isMulticastAddress()
                || localAddresses.contains(address)
                || gatewayAddresses.contains(address)) {
            return true;
        }
        for (CidrBlock own : ownServiceSubnets) {
            if (own.matches(address)) {
                return true;
            }
        }
        if (isInternalOrSpecialAddress(address)) {
            for (CidrBlock allowed : allowedInternalSubnets) {
                if (allowed.matches(address)) {
                    return false;
                }
            }
            return true;
        }
        return false;
    }

    private static boolean isInternalOrSpecialAddress(InetAddress address) {
        if (address.isSiteLocalAddress()) {
            return true;
        }
        byte[] bytes = address.getAddress();
        if (bytes.length == 4) {
            int b0 = bytes[0] & 0xFF;
            int b1 = bytes[1] & 0xFF;
            if (b0 == 100 && (b1 & 0xC0) == 64) { // 100.64.0.0/10 CGNAT
                return true;
            }
            if (b0 == 192 && b1 == 0 && (bytes[2] & 0xFF) == 0) { // 192.0.0.0/24 IETF protocol assignments
                return true;
            }
            return b0 == 198 && (b1 == 18 || b1 == 19); // 198.18.0.0/15 benchmarking
        }
        if (bytes.length == 16) {
            return (bytes[0] & 0xFE) == 0xFC; // fc00::/7 IPv6 ULA
        }
        return false;
    }

    private static boolean isForbiddenHostname(String host) {
        if (PLATFORM_SERVICE_HOSTS.contains(host)) {
            return true;
        }
        return host.endsWith(".localhost")
                || host.endsWith(".local")
                || host.endsWith(".internal");
    }

    private static String normalizeHost(String rawHost) {
        String h = unbracket(rawHost.trim()).toLowerCase(Locale.ROOT);
        while (h.endsWith(".")) {
            h = h.substring(0, h.length() - 1);
        }
        return h;
    }

    private static String unbracket(String host) {
        if (host.startsWith("[") && host.endsWith("]") && host.length() >= 2) {
            return host.substring(1, host.length() - 1);
        }
        return host;
    }

    private static boolean isIpLiteral(String host) {
        if (host.isEmpty()) {
            return false;
        }
        if ((host.startsWith("[") && host.endsWith("]")) || host.indexOf(':') >= 0) {
            return true;
        }
        int dots = 0;
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            if (c == '.') {
                dots++;
            } else if (c < '0' || c > '9') {
                return false;
            }
        }
        return dots == 3;
    }

    private static InetAddress normalizeAddress(InetAddress addr) {
        byte[] bytes = addr.getAddress();
        if (bytes.length == 16) {
            boolean v4Mapped = true;
            for (int i = 0; i < 10; i++) {
                if (bytes[i] != 0) {
                    v4Mapped = false;
                    break;
                }
            }
            if (v4Mapped && bytes[10] == (byte) 0xFF && bytes[11] == (byte) 0xFF) {
                try {
                    return InetAddress.getByAddress(Arrays.copyOfRange(bytes, 12, 16));
                } catch (UnknownHostException ex) {
                    return addr;
                }
            }
        }
        return addr;
    }

    private static DomainException blocked(boolean webhook) {
        return webhook ? webhookBlocked() : smtpBlocked();
    }

    private static DomainException webhookBlocked() {
        return new DomainException("WEBHOOK_TARGET_BLOCKED", "Webhook target is not allowed");
    }

    private static DomainException smtpBlocked() {
        return new DomainException("SMTP_TARGET_BLOCKED", "Mail server target is not allowed");
    }

    static List<CidrBlock> parseCidrs(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        List<CidrBlock> result = new ArrayList<>();
        for (String token : raw.split(",")) {
            String trimmed = token.trim();
            if (!trimmed.isEmpty()) {
                result.add(CidrBlock.parse(trimmed));
            }
        }
        return result;
    }

    private record NetworkSnapshot(Set<InetAddress> localAddresses, List<CidrBlock> ownServiceSubnets) {
    }

    private static NetworkSnapshot detectNetworkInterfaces() {
        Set<InetAddress> locals = new HashSet<>();
        List<CidrBlock> subnets = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            if (interfaces != null) {
                while (interfaces.hasMoreElements()) {
                    NetworkInterface iface = interfaces.nextElement();
                    for (InterfaceAddress ifAddr : iface.getInterfaceAddresses()) {
                        InetAddress addr = normalizeAddress(ifAddr.getAddress());
                        locals.add(addr);
                        if (!addr.isLoopbackAddress() && !addr.isLinkLocalAddress() && !addr.isAnyLocalAddress()) {
                            short prefix = ifAddr.getNetworkPrefixLength();
                            int minPrefix = addr instanceof Inet4Address ? 8 : 32;
                            if (prefix >= minPrefix) {
                                subnets.add(CidrBlock.fromInterface(addr, prefix));
                            }
                        }
                    }
                }
            }
        } catch (Exception ignored) {
            // Loopback, link-local and private defaults still apply.
        }
        return new NetworkSnapshot(Set.copyOf(locals), List.copyOf(subnets));
    }

    static Set<InetAddress> localAddresses() {
        return detectNetworkInterfaces().localAddresses();
    }

    static Set<InetAddress> detectRouteGateways() {
        Set<InetAddress> gateways = new HashSet<>();
        Path routeFile = Path.of("/proc/net/route");
        try {
            if (!Files.isReadable(routeFile)) {
                return gateways;
            }
            for (String line : Files.readAllLines(routeFile)) {
                InetAddress parsed = parseProcRouteGateway(line, ByteOrder.nativeOrder());
                if (parsed != null) {
                    gateways.add(parsed);
                }
            }
        } catch (Exception ignored) {
            // Fall back to interface subnet .1 gateway detection.
        }
        return gateways;
    }

    static InetAddress parseProcRouteGateway(String line, ByteOrder order) {
        if (line == null || line.isBlank() || line.startsWith("Iface")) {
            return null;
        }
        String[] fields = line.trim().split("\\s+");
        if (fields.length < 3 || fields[2].length() != 8 || "00000000".equals(fields[2])) {
            return null;
        }
        try {
            int raw = Integer.parseUnsignedInt(fields[2], 16);
            byte[] bytes = ByteBuffer.allocate(4).order(order).putInt(raw).array();
            InetAddress addr = InetAddress.getByAddress(bytes);
            return addr.isAnyLocalAddress() ? null : addr;
        } catch (Exception ex) {
            return null;
        }
    }

    private static InetAddress firstHostOfIpv4(CidrBlock subnet) {
        byte[] net = subnet.network();
        if (net.length != 4 || subnet.prefixBits() > 29) {
            return null;
        }
        byte[] host = Arrays.copyOf(net, 4);
        host[3] = (byte) ((host[3] & 0xFF) | 1);
        try {
            return InetAddress.getByAddress(host);
        } catch (UnknownHostException ex) {
            return null;
        }
    }
}
