package xyz.atmerek.haproxycompat.fabric;

import net.fabricmc.api.DedicatedServerModInitializer;
import xyz.atmerek.haproxycompat.HAProxyCompatConfig;

// Fabric entrypoint. Declared as "server" in fabric.mod.json, so it runs only on dedicated servers.
public final class HAProxyCompatFabric implements DedicatedServerModInitializer {

    @Override
    public void onInitializeServer() {
        final FabricConfig config = FabricConfig.loadOrCreate();
        HAProxyCompatConfig.init(
                () -> config.enabled,
                () -> config.requireProxyProtocol,
                () -> config.logConnections,
                () -> config.trustedProxies,
                () -> config.kickMessage
        );
        HAProxyCompatConfig.LOGGER.info("HAProxyCompat loaded (Fabric dedicated server). PROXY protocol v1/v2 support is ready.");
        HAProxyCompatConfig.logStatus();
    }
}
