package xyz.atmerek.haproxycompat;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProxyProtocolDetectorTest {

    private static final byte[] PAYLOAD = {0x10, 0x00, 0x01, 0x02, 0x03};
    private static final byte[] V2_SIGNATURE = {
            0x0D, 0x0A, 0x0D, 0x0A, 0x00, 0x0D, 0x0A, 0x51, 0x55, 0x49, 0x54, 0x0A
    };
    private static final String TRUSTED = "127.0.0.1";
    private static final String UNTRUSTED = "192.0.2.1";

    private boolean requireProxy;
    private String kickMessage;

    @BeforeEach
    void setUp() {
        requireProxy = true;
        kickMessage = "kicked";
        HAProxyCompatConfig.init(() -> true, () -> requireProxy, () -> true,
                () -> List.of("127.0.0.1/32", "::1/128"), () -> kickMessage);
    }

    @Test
    void v1HeaderAppliesAddress() throws Exception {
        final TestChannel channel = new TestChannel(TRUSTED);
        channel.send(concat(v1("PROXY TCP4 203.0.113.10 127.0.0.1 40001 25565"), PAYLOAD));
        assertApplied(channel, "203.0.113.10", 40001);
    }

    @Test
    void v1HeaderInSingleBytes() throws Exception {
        final TestChannel channel = new TestChannel(TRUSTED);
        channel.sendByteByByte(concat(v1("PROXY TCP4 203.0.113.10 127.0.0.1 40001 25565"), PAYLOAD));
        assertApplied(channel, "203.0.113.10", 40001);
    }

    @Test
    void v1UnknownLeavesAddress() throws Exception {
        final TestChannel channel = new TestChannel(TRUSTED);
        channel.send(concat(v1("PROXY UNKNOWN"), PAYLOAD));
        assertServedWithoutAddress(channel);
    }

    @Test
    void v2Ipv4InSingleBytes() throws Exception {
        final TestChannel channel = new TestChannel(TRUSTED);
        channel.sendByteByByte(concat(v2(0x21, 0x11, addresses("203.0.113.10", "127.0.0.1", 40001)), PAYLOAD));
        assertApplied(channel, "203.0.113.10", 40001);
    }

    @Test
    void v2Ipv6FromIpv6Proxy() throws Exception {
        final TestChannel channel = new TestChannel("::1");
        channel.send(concat(v2(0x21, 0x21, addresses("2001:db8::10", "::1", 40002)), PAYLOAD));
        assertApplied(channel, "2001:db8::10", 40002);
    }

    @Test
    void v2LocalLeavesAddress() throws Exception {
        final TestChannel channel = new TestChannel(TRUSTED);
        channel.send(concat(v2(0x20, 0x00, new byte[0]), PAYLOAD));
        assertServedWithoutAddress(channel);
    }

    @Test
    void v2UnixSocketLeavesAddress() throws Exception {
        final byte[] paths = new byte[216];
        final byte[] path = "/run/client.sock".getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(path, 0, paths, 0, path.length);
        System.arraycopy(path, 0, paths, 108, path.length);
        final TestChannel channel = new TestChannel(TRUSTED);
        channel.send(concat(v2(0x21, 0x31, paths), PAYLOAD));
        assertServedWithoutAddress(channel);
    }

    @Test
    void untrustedHeaderIsDropped() throws Exception {
        final TestChannel channel = new TestChannel(UNTRUSTED);
        channel.send(concat(v1("PROXY TCP4 203.0.113.10 127.0.0.1 40001 25565"), PAYLOAD));
        assertFalse(channel.isOpen());
        assertNull(channel.connection.address);
        assertEquals(0, channel.received().length);
    }

    @Test
    void untrustedHeaderIsDroppedWhenProxyIsOptional() throws Exception {
        requireProxy = false;
        untrustedHeaderIsDropped();
    }

    @Test
    void directConnectionIsRejected() throws Exception {
        final TestChannel channel = new TestChannel(TRUSTED);
        channel.send(PAYLOAD);
        assertTrue(ProxyProtocolDetector.isRejected(channel));
        assertArrayEquals(PAYLOAD, channel.received());
    }

    @Test
    void nullKickMessageStillRejects() throws Exception {
        kickMessage = null;
        directConnectionIsRejected();
        assertEquals(HAProxyCompatConfig.DEFAULT_KICK_MESSAGE, HAProxyCompatConfig.kickMessage());
    }

    @Test
    void directConnectionPassesWhenProxyIsOptional() throws Exception {
        requireProxy = false;
        final TestChannel channel = new TestChannel(UNTRUSTED);
        channel.send(PAYLOAD);
        assertServedWithoutAddress(channel);
    }

    @Test
    void legacyPingsAreClosed() throws Exception {
        for (final byte[] ping : List.of(bytes(0xFE), bytes(0xFE, 0x01), bytes(0xFE, 0x01, 0xFA, 0x00, 0x0B))) {
            final TestChannel channel = new TestChannel(UNTRUSTED);
            channel.send(ping);
            assertFalse(channel.isOpen());
            assertEquals(0, channel.received().length);
        }
    }

    @Test
    void legacyPingPassesWhenProxyIsOptional() throws Exception {
        requireProxy = false;
        final TestChannel channel = new TestChannel(UNTRUSTED);
        channel.send(bytes(0xFE, 0x01));
        assertTrue(channel.isOpen());
        assertArrayEquals(bytes(0xFE, 0x01), channel.received());
    }

    // 0xFE 0x01 is also the length prefix of a 254-byte handshake (packet id 0x00 follows).
    @Test
    void longModernHandshakeIsNotALegacyPing() throws Exception {
        final TestChannel channel = new TestChannel(UNTRUSTED);
        final byte[] handshake = bytes(0xFE, 0x01, 0x00, 0x00);
        channel.send(handshake);
        assertTrue(channel.isOpen());
        assertTrue(ProxyProtocolDetector.isRejected(channel));
        assertArrayEquals(handshake, channel.received());
    }

    private static void assertApplied(final TestChannel channel, final String ip, final int port) throws Exception {
        assertEquals(new InetSocketAddress(InetAddress.getByName(ip), port), channel.connection.address);
        assertServed(channel);
    }

    private static void assertServedWithoutAddress(final TestChannel channel) {
        assertNull(channel.connection.address);
        assertServed(channel);
    }

    private static void assertServed(final TestChannel channel) {
        assertTrue(channel.isOpen());
        assertFalse(ProxyProtocolDetector.isRejected(channel));
        assertArrayEquals(PAYLOAD, channel.received());
    }

    private static byte[] v1(final String line) {
        return (line + "\r\n").getBytes(StandardCharsets.US_ASCII);
    }

    private static byte[] v2(final int versionAndCommand, final int familyAndTransport, final byte[] body) {
        return concat(V2_SIGNATURE, bytes(versionAndCommand, familyAndTransport, body.length >> 8, body.length & 0xFF), body);
    }

    private static byte[] addresses(final String source, final String destination, final int sourcePort) throws Exception {
        return concat(InetAddress.getByName(source).getAddress(), InetAddress.getByName(destination).getAddress(),
                bytes(sourcePort >> 8, sourcePort & 0xFF, 25565 >> 8, 25565 & 0xFF));
    }

    private static byte[] bytes(final int... values) {
        final byte[] out = new byte[values.length];
        for (int i = 0; i < values.length; i++) {
            out[i] = (byte) values[i];
        }
        return out;
    }

    private static byte[] concat(final byte[]... parts) {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (final byte[] part : parts) {
            out.writeBytes(part);
        }
        return out.toByteArray();
    }

    // Stands in for Minecraft's Connection at the end of the pipeline.
    private static final class FakeConnection extends ChannelInboundHandlerAdapter implements HAProxyConnectionBridge {
        private SocketAddress address;

        @Override
        public void haproxycompat$setRealAddress(final SocketAddress realAddress) {
            address = realAddress;
        }

        @Override
        public Channel haproxycompat$channel() {
            throw new UnsupportedOperationException();
        }
    }

    private static final class TestChannel extends EmbeddedChannel {
        private final FakeConnection connection = new FakeConnection();
        private final SocketAddress peer;

        private TestChannel(final String peerIp) throws Exception {
            peer = new InetSocketAddress(InetAddress.getByName(peerIp), 50000);
            pipeline().addLast(new ProxyProtocolDetector(), connection);
        }

        @Override
        protected SocketAddress remoteAddress0() {
            return peer;
        }

        private void send(final byte[] data) {
            writeInbound(Unpooled.copiedBuffer(data));
        }

        private void sendByteByByte(final byte[] data) {
            for (int i = 0; i < data.length; i++) {
                send(Arrays.copyOfRange(data, i, i + 1));
            }
        }

        private byte[] received() {
            final ByteArrayOutputStream out = new ByteArrayOutputStream();
            for (ByteBuf buf = readInbound(); buf != null; buf = readInbound()) {
                final byte[] part = new byte[buf.readableBytes()];
                buf.readBytes(part);
                buf.release();
                out.writeBytes(part);
            }
            return out.toByteArray();
        }
    }
}
