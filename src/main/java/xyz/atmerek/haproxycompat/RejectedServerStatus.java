package xyz.atmerek.haproxycompat;

import com.google.gson.JsonObject;
import com.mojang.serialization.JsonOps;
import net.minecraft.network.protocol.status.ServerStatus;

// The status shown to direct connections on a proxy-only server: the kick message as the MOTD and a
// protocol version no client matches (red X). Built through Minecraft's own codec because the
// ServerStatus constructor differs between versions (26.4 added a component).
public final class RejectedServerStatus {

    private static final String VERSION_NAME = "Proxy required";
    private static final int UNMATCHABLE_PROTOCOL = -1;

    private RejectedServerStatus() {}

    public static ServerStatus create(final String reason) {
        final JsonObject version = new JsonObject();
        version.addProperty("name", VERSION_NAME);
        version.addProperty("protocol", UNMATCHABLE_PROTOCOL);
        final JsonObject status = new JsonObject();
        status.addProperty("description", reason);
        status.add("version", version);
        return ServerStatus.CODEC.parse(JsonOps.INSTANCE, status).getOrThrow();
    }
}
