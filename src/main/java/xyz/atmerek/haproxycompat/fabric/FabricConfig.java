package xyz.atmerek.haproxycompat.fabric;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import net.fabricmc.loader.api.FabricLoader;
import xyz.atmerek.haproxycompat.HAProxyCompatConfig;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;

public final class FabricConfig {

    private static final List<String> DEFAULT_TRUSTED_PROXIES = List.of("127.0.0.1/32", "::1/128");

    public boolean enabled = true;
    public boolean requireProxyProtocol = true;
    public List<String> trustedProxies = DEFAULT_TRUSTED_PROXIES;
    public boolean logConnections = false;
    public String kickMessage = HAProxyCompatConfig.DEFAULT_KICK_MESSAGE;

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    public static FabricConfig loadOrCreate() {
        final Path configFile = FabricLoader.getInstance().getConfigDir().resolve("haproxycompat.json");
        if (Files.exists(configFile)) {
            try (final Reader reader = Files.newBufferedReader(configFile)) {
                return parse(reader);
            } catch (final IOException | JsonParseException e) {
                HAProxyCompatConfig.LOGGER.error("Failed to read {}, using defaults: {}", configFile, e.getMessage());
                return new FabricConfig();
            }
        }
        final FabricConfig defaults = new FabricConfig();
        try {
            Files.createDirectories(configFile.getParent());
            try (final Writer writer = Files.newBufferedWriter(configFile)) {
                GSON.toJson(defaults, writer);
            }
            HAProxyCompatConfig.LOGGER.info("Created default config at {}", configFile);
        } catch (final IOException e) {
            HAProxyCompatConfig.LOGGER.error("Failed to write default config: {}", e.getMessage());
        }
        return defaults;
    }

    // Missing keys keep their defaults; explicit nulls are replaced with them.
    static FabricConfig parse(final Reader reader) {
        final FabricConfig loaded = GSON.fromJson(reader, FabricConfig.class);
        if (loaded == null) {
            return new FabricConfig();
        }
        loaded.trustedProxies = loaded.trustedProxies == null
                ? DEFAULT_TRUSTED_PROXIES
                : loaded.trustedProxies.stream().filter(Objects::nonNull).toList();
        if (loaded.kickMessage == null) {
            loaded.kickMessage = HAProxyCompatConfig.DEFAULT_KICK_MESSAGE;
        }
        return loaded;
    }
}
