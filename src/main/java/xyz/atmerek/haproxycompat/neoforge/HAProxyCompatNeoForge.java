package xyz.atmerek.haproxycompat.neoforge;

import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.fml.event.lifecycle.FMLCommonSetupEvent;
import xyz.atmerek.haproxycompat.HAProxyCompatConfig;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Set;

// NeoForge entrypoint. Dedicated-server only; the actual work is done by the mixins.
@Mod(value = HAProxyCompatConfig.MOD_ID, dist = Dist.DEDICATED_SERVER)
public final class HAProxyCompatNeoForge {

    private static final Set<String> LOCAL_CONFIG_TYPE_NAMES = Set.of("COMMON", "LOCAL");
    private static final String CONFIG_FILE_NAME = HAProxyCompatConfig.MOD_ID + "-common.toml";

    public HAProxyCompatNeoForge(final IEventBus modEventBus, final ModContainer container) {
        container.registerConfig(findLocalConfigType(), NeoForgeConfig.SPEC, CONFIG_FILE_NAME);
        HAProxyCompatConfig.init(
                NeoForgeConfig.ENABLED::get,
                NeoForgeConfig.REQUIRE_PROXY_PROTOCOL::get,
                NeoForgeConfig.LOG_CONNECTIONS::get,
                () -> new ArrayList<>(NeoForgeConfig.TRUSTED_PROXIES.get()),
                NeoForgeConfig.KICK_MESSAGE::get
        );
        modEventBus.addListener(this::onCommonSetup);
        HAProxyCompatConfig.LOGGER.info("HAProxyCompat loaded (NeoForge dedicated server). PROXY protocol v1/v2 support is ready.");
    }

    private static ModConfig.Type findLocalConfigType() {
        for (final ModConfig.Type type : ModConfig.Type.values()) {
            if (LOCAL_CONFIG_TYPE_NAMES.contains(type.name())) {
                return type;
            }
        }
        throw new IllegalStateException("No local config type in " + Arrays.toString(ModConfig.Type.values()));
    }

    // The config file is loaded by now, so the logged values are the real ones.
    private void onCommonSetup(final FMLCommonSetupEvent event) {
        HAProxyCompatConfig.logStatus();
    }
}
