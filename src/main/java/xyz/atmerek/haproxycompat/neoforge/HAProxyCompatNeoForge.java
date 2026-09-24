package xyz.atmerek.haproxycompat.neoforge;

import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.config.ModConfig;
import net.neoforged.fml.event.lifecycle.FMLCommonSetupEvent;
import xyz.atmerek.haproxycompat.HAProxyCompatConfig;

import java.util.ArrayList;

// NeoForge entrypoint. Dedicated-server only; the actual work is done by the mixins.
@Mod(value = HAProxyCompatConfig.MOD_ID, dist = Dist.DEDICATED_SERVER)
public final class HAProxyCompatNeoForge {

    public HAProxyCompatNeoForge(final IEventBus modEventBus, final ModContainer container) {
        container.registerConfig(ModConfig.Type.COMMON, NeoForgeConfig.SPEC);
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

    // The config file is loaded by now, so the logged values are the real ones.
    private void onCommonSetup(final FMLCommonSetupEvent event) {
        HAProxyCompatConfig.logStatus();
    }
}
