package io.aether.cli;

import io.aether.cloud.client.AetherCloudClient;
import io.aether.cloud.client.MessageNode;
import io.aether.net.fastMeta.DeserializerPackNumber;
import io.aether.net.fastMeta.SerializerPackNumber;
import io.aether.utils.dataio.DataInOut;
import io.aether.utils.dataio.DataInOutStatic;

import java.util.Arrays;
import java.util.UUID;
import java.util.function.Consumer;

final class ProfilePeer {
    private static final int MAGIC = 0x31444d41;
    private static final byte[] EMPTY_UID = new byte[16];
    private final MessageNode node;
    private final byte[] epoch = ProfileAccounts.RANDOM.generateSeed(16);
    private final boolean raw;
    private long sequence;

    ProfilePeer(AetherCloudClient client, UUID service, Consumer<byte[]> receive) {
        node = client.getMessageNode(service);
        raw = Boolean.getBoolean("aether.profile.rawMessages");
        node.toConsumer(data -> {
            byte[] payload = raw ? data : unpack(data);
            if (payload != null) receive.accept(payload);
        });
    }

    void send(byte[] data) {
        node.send(raw ? data : pack(data, epoch, ++sequence));
    }

    static byte[] pack(byte[] data, byte[] epoch, long number) {
        var out = new DataInOut(data.length + 64);
        out.writeInt(MAGIC);
        out.write(epoch);
        out.writeLong(number);
        out.writeInt(0);
        SerializerPackNumber.INSTANCE.put(out, data.length);
        out.write(data);
        out.write(EMPTY_UID);
        out.writeShort((short) 1);
        return out.toArray();
    }

    static byte[] unpack(byte[] wire) {
        if (wire.length < 52 || wire.length > 128 * 1024 + 64) return null;
        try {
            var in = new DataInOutStatic(wire);
            if (in.readInt() != MAGIC || Arrays.equals(wire, 4, 20, EMPTY_UID, 0, 16)) return null;
            in.skipBytes(16);
            if (in.readLong() == 0 || in.readInt() != 0) return null;
            long size = DeserializerPackNumber.INSTANCE.put(in).longValue();
            if (size != in.getSizeForRead() - 18 || size < 1) return null;
            byte[] payload = new byte[(int) size];
            in.read(payload, 0, payload.length);
            if (!Arrays.equals(wire, wire.length - 18, wire.length - 2, EMPTY_UID, 0, 16)
                    || wire[wire.length - 2] != 1 || wire[wire.length - 1] != 0) return null;
            return payload;
        } catch (RuntimeException malformed) {
            return null;
        }
    }
}
