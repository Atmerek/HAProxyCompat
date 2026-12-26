package xyz.atmerek.haproxycompat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetAddress;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CidrRangeTest {

    @ParameterizedTest
    @CsvSource({
            "10.0.0.0/8,         10.255.1.2,   true",
            "10.0.0.0/8,         11.0.0.1,     false",
            "192.168.4.0/22,     192.168.7.9,  true",
            "192.168.4.0/22,     192.168.8.1,  false",
            "127.0.0.1,          127.0.0.1,    true",
            "127.0.0.1,          127.0.0.2,    false",
            "0.0.0.0/0,          203.0.113.1,  true",
            "0.0.0.0/0,          2001:db8::1,  false",
            "2001:db8::/33,      2001:db8:7fff::1, true",
            "2001:db8::/33,      2001:db8:8000::1, false",
            "::1,                ::1,          true",
            "::ffff:10.0.0.5,    10.0.0.5,     true",
            "' 10.0.0.0 / 8 ',   10.1.1.1,     true",
    })
    void contains(final String range, final String address, final boolean expected) throws Exception {
        assertEquals(expected, CidrRange.parse(range).contains(InetAddress.getByName(address)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "/8", "localhost", "proxy:25565", "999.1.1.1", "192.168/16", "10.0.0.0/33", "::1/129",
            "10.0.0.0/-1", "10.0.0.0/x", "10.0.0.0/"})
    void rejectsInvalid(final String range) {
        assertThrows(IllegalArgumentException.class, () -> CidrRange.parse(range));
    }

    @Test
    void trustedProxiesSkipInvalidEntriesAndFollowReloads() throws Exception {
        final AtomicReference<List<String>> entries = new AtomicReference<>(List.of("nonsense", "10.0.0.5"));
        HAProxyCompatConfig.init(() -> true, () -> true, () -> false, entries::get, () -> "kicked");
        final InetAddress first = InetAddress.getByName("10.0.0.5");
        final InetAddress second = InetAddress.getByName("10.0.0.6");
        assertTrue(HAProxyCompatConfig.isTrusted(first));
        assertFalse(HAProxyCompatConfig.isTrusted(second));

        entries.set(List.of("10.0.0.6"));
        assertFalse(HAProxyCompatConfig.isTrusted(first));
        assertTrue(HAProxyCompatConfig.isTrusted(second));

        entries.set(List.of());
        assertFalse(HAProxyCompatConfig.isTrusted(second));
        assertFalse(HAProxyCompatConfig.isTrusted(null));
    }
}
