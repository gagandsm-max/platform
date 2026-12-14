package com.platform.core.domain.recurring;

import com.platform.core.domain.DomainException;
import java.net.InetAddress;
import java.net.UnknownHostException;

/** Bounded literal-IP ICMP parameters; no credentials or DNS resolution. */
public record IcmpParams(String target, int ipVersion, int samples, long timeoutMs) {
    public IcmpParams {
        boolean ipv4 = target != null && target.matches("[0-9]+\\.[0-9]+\\.[0-9]+\\.[0-9]+");
        boolean ipv6 = target != null && target.contains(":") && target.matches("[0-9A-Fa-f:]+");
        if (target == null || target.length() > 45 || (!ipv4 && !ipv6) || (ipVersion != 4 && ipVersion != 6)
                || samples < 1 || samples > 8 || timeoutMs < 1 || timeoutMs > 10_000) {
            throw new DomainException("VALIDATION_FAILED", "ICMP requires bounded literal IP, samples and timeout");
        }
        try {
            int actual = InetAddress.getByName(target).getAddress().length == 4 ? 4 : 6;
            if (actual != ipVersion) throw new UnknownHostException();
        } catch (UnknownHostException ex) {
            throw new DomainException("VALIDATION_FAILED", "ICMP target and IP version mismatch");
        }
    }
}
