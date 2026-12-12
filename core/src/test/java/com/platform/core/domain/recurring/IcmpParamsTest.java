package com.platform.core.domain.recurring;

import com.platform.core.domain.DomainException;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class IcmpParamsTest {
    @Test void literalFamiliesAndBounds() {
        assertEquals(4, new IcmpParams("192.0.2.1", 4, 8, 10_000).ipVersion());
        assertEquals(6, new IcmpParams("2001:db8::1", 6, 1, 1).ipVersion());
        for (String target : new String[]{"example.invalid", "127.1", "999.1.1.1", "::x", "fe80::1%eth0"})
            assertThrows(DomainException.class, () -> new IcmpParams(target, 4, 1, 1));
        assertThrows(DomainException.class, () -> new IcmpParams("192.0.2.1", 6, 1, 1));
        assertThrows(DomainException.class, () -> new IcmpParams("192.0.2.1", 4, 9, 1));
        assertThrows(DomainException.class, () -> new IcmpParams("192.0.2.1", 4, 1, 10_001));
    }
    @Test void jsonRoundTripAndStrictParameters() {
        var value = new IcmpParams("192.0.2.1", 4, 2, 1000);
        assertEquals(value, RecurringScheduleBounds.parseIcmp(RecurringScheduleBounds.canonicalizeIcmpJson(value)));
        for (String extra : new String[]{",\"community\":\"secret\"", ",\"unknown\":true"})
            assertThrows(DomainException.class, () -> RecurringScheduleBounds.parseIcmp("{\"target\":\"192.0.2.1\",\"ipVersion\":4,\"samples\":2,\"timeoutMs\":1000"+extra+"}"));
        assertThrows(DomainException.class, () -> RecurringScheduleBounds.parseIcmp("{\"target\":\"192.0.2.1\",\"ipVersion\":4,\"samples\":2.5,\"timeoutMs\":1000}"));
    }
}
