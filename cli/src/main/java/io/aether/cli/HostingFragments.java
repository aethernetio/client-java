package io.aether.cli;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.function.Consumer;

/** AppTraverse P2pMessageFragment inside a native Æther PeerDelivery. */
final class HostingFragments {
    private static final int HEADER = 34;
    private static final int FRAGMENT = 1024;

    private static long[] checksum(byte[] data) {
        long a = 0xcbf29ce484222325L;
        long b = 1099511628211L;
        for (byte item : data) {
            int value = item & 255;
            a = (a ^ value) * 1099511628211L;
            b ^= value + 0x9e3779b97f4a7c15L + (b << 6) + (b >>> 2);
        }
        return new long[]{a, b};
    }

    static void send(byte[] data, Consumer<byte[]> sender) {
        var sum = checksum(data);
        for (int offset = 0; offset < data.length; offset += FRAGMENT) {
            int length = Math.min(FRAGMENT, data.length - offset);
            var buffer = ByteBuffer.allocate(HEADER + length).order(ByteOrder.LITTLE_ENDIAN);
            buffer.putShort((short) 1).putLong(sum[0]).putLong(sum[1]).putInt(data.length);
            buffer.putInt(FRAGMENT).putInt(offset / FRAGMENT).putInt(length).put(data, offset, length);
            sender.accept(buffer.array());
        }
    }

    static byte[] reply(byte[] packet) {
        // The managed Hosting API bounds responses to one native fragment.
        if (packet.length <= HEADER || packet.length > HEADER + 4096) return null;
        var buffer = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN);
        if (buffer.getShort() != 1) return null;
        long a = buffer.getLong(), b = buffer.getLong();
        int size = buffer.getInt(), capacity = buffer.getInt();
        if (size != packet.length - HEADER || capacity < Math.max(64, size) || capacity > 65535
                || buffer.getInt() != 0 || buffer.getInt() != size) return null;
        var data = Arrays.copyOfRange(packet, HEADER, packet.length);
        long[] sum = checksum(data);
        return sum[0] == a && sum[1] == b ? data : null;
    }
}
