package xyz.atmerek.haproxycompat;

import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.haproxy.HAProxyCommand;
import io.netty.handler.codec.haproxy.HAProxyMessage;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.Map;

// Takes the decoded HAProxyMessage, pulls out the real client address, and writes it onto the Connection.
// The message is consumed here, not forwarded; later traffic passes through.
public final class ProxyProtocolHandler extends ChannelInboundHandlerAdapter {

    private final boolean logConnections;

    public ProxyProtocolHandler(final boolean logConnections) {
        this.logConnections = logConnections;
    }

    @Override
    public void channelRead(final ChannelHandlerContext ctx, final Object msg) throws Exception {
        if (msg instanceof HAProxyMessage proxy) {
            try {
                final String source = proxy.sourceAddress();
                // Null for a Unix socket path as well: that is not an IP and must not be resolved.
                final InetAddress client = source == null ? null : CidrRange.parseIp(source);
                if (proxy.command() == HAProxyCommand.LOCAL || client == null) {
                    // Health check / no client IP: leave the connection as-is.
                    if (logConnections) {
                        HAProxyCompatConfig.LOGGER.info(
                                "PROXY LOCAL/health-check from {} (no client address applied)",
                                ctx.channel().remoteAddress());
                    }
                } else {
                    final InetSocketAddress realAddress = new InetSocketAddress(client, proxy.sourcePort());
                    applyToConnection(ctx, realAddress);
                    if (logConnections) {
                        HAProxyCompatConfig.LOGGER.info("PROXY {} -> real client {}",
                                ctx.channel().remoteAddress(), realAddress);
                    }
                }
            } finally {
                proxy.release();
            }
            return;
        }

        super.channelRead(ctx, msg);
    }

    // Find the Connection in the pipeline (by type, not name) and overwrite its stored address.
    private static void applyToConnection(final ChannelHandlerContext ctx, final InetSocketAddress realAddress) {
        for (final Map.Entry<String, ChannelHandler> entry : ctx.pipeline()) {
            if (entry.getValue() instanceof HAProxyConnectionBridge bridge) {
                bridge.haproxycompat$setRealAddress(realAddress);
                return;
            }
        }
    }
}
