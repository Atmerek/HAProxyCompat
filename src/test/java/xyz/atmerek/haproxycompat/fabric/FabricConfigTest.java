package xyz.atmerek.haproxycompat.fabric;

import com.google.gson.JsonParseException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import xyz.atmerek.haproxycompat.HAProxyCompatConfig;

import java.io.StringReader;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FabricConfigTest {

    private static final List<String> DEFAULT_PROXIES = List.of("127.0.0.1/32", "::1/128");

    @Test
    void readsAllSettings() {
        final FabricConfig config = parse("""
                // comment, as shown in the README
                {
                  "enabled": false,
                  "requireProxyProtocol": false,
                  "trustedProxies": ["10.0.0.5"],
                  "logConnections": true,
                  "kickMessage": "go away"
                }
                """);
        assertFalse(config.enabled);
        assertFalse(config.requireProxyProtocol);
        assertEquals(List.of("10.0.0.5"), config.trustedProxies);
        assertTrue(config.logConnections);
        assertEquals("go away", config.kickMessage);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "{}", "null",
            "{\"enabled\": null, \"requireProxyProtocol\": null, \"trustedProxies\": null, \"kickMessage\": null}"})
    void missingAndNullValuesBecomeDefaults(final String json) {
        final FabricConfig config = parse(json);
        assertTrue(config.enabled);
        assertTrue(config.requireProxyProtocol);
        assertEquals(DEFAULT_PROXIES, config.trustedProxies);
        assertFalse(config.logConnections);
        assertEquals(HAProxyCompatConfig.DEFAULT_KICK_MESSAGE, config.kickMessage);
    }

    @Test
    void trustedProxiesKeepEmptyListAndDropNullEntries() {
        assertEquals(List.of(), parse("{\"trustedProxies\": []}").trustedProxies);
        assertEquals(List.of("::1"), parse("{\"trustedProxies\": [null, \"::1\"]}").trustedProxies);
    }

    // loadOrCreate catches this type and falls back to the defaults.
    @ParameterizedTest
    @ValueSource(strings = {"{\"trustedProxies\": [\"127.0.0.1\" ", "{\"enabled\": true,, }", "{\"trustedProxies\": \"127.0.0.1\"}", "[]"})
    void malformedJsonThrowsParseException(final String json) {
        assertThrows(JsonParseException.class, () -> parse(json));
    }

    private static FabricConfig parse(final String json) {
        return FabricConfig.parse(new StringReader(json));
    }
}
