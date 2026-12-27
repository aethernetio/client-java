package io.aether.cli;

import io.aether.cloud.client.AetherCloudClient;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

final class ProfilePublish {
    private static final int PROTOCOL = 0x534e0001;
    private static final int BEGIN = 18, CHUNK = 19, FINISH = 20, PROMOTE = 21, REPLY = 90;
    private static final int BLOCK = 48 * 1024;
    private static final int MAX_FILE = 128 * 1024 * 1024;

    interface Transport {
        byte[] exchange(int command, byte[] body) throws Exception;
    }

    static void validate(String[] args) {
        ProfileCli.uid(args[0]);
        if (args.length == 4 || args.length == 5) {
            if (args.length == 5) ProfileCli.uid(args[4]);
            var space = args[1].split("/", -1);
            if (space.length != 2 || !space[1].matches("[a-z0-9_-]{1,64}")
                    || !args[2].matches("[a-z0-9_-]{1,64}") || !Files.isRegularFile(Path.of(args[3]))) {
                throw new IllegalArgumentException();
            }
            ProfileCli.uid(space[0]);
            return;
        }
        if (!args[1].matches("[a-z0-9_-]{1,64}") || !args[3].matches("[a-z0-9_-]{1,64}")
                || !args[2].matches("windows|android") || !args[5].matches("beta|stable")
                || !Files.isRegularFile(Path.of(args[4]))) throw new IllegalArgumentException();
    }

    private static ByteBuffer little(int capacity) {
        return ByteBuffer.allocate(capacity).order(ByteOrder.LITTLE_ENDIAN);
    }

    private static void text(ByteBuffer out, String value) {
        byte[] data = value.getBytes(StandardCharsets.UTF_8);
        out.putLong(data.length).put(data);
    }

    private static long offset(byte[] reply) throws IOException {
        if (reply.length != 8) throw new IOException();
        return ByteBuffer.wrap(reply).order(ByteOrder.LITTLE_ENDIAN).getLong();
    }

    static String publish(String[] args, Transport transport) throws Exception {
        boolean space = args.length == 4 || args.length == 5;
        Path path = Path.of(args[space ? 3 : 4]);
        long size = Files.size(path);
        if (size <= 0 || size > MAX_FILE) throw new IOException();
        var hash = MessageDigest.getInstance("SHA-256");
        try (var file = Files.newInputStream(path)) {
            var buffer = new byte[BLOCK];
            for (int n; (n = file.read(buffer)) != -1;) hash.update(buffer, 0, n);
        }
        var digest = HexFormat.of().formatHex(hash.digest());
        var data = little(BLOCK + 512);
        text(data, args[1]);
        if (!space) {
            text(data, "");
            text(data, args[2]);
        }
        text(data, args[space ? 2 : 3]);
        if (args.length == 5) text(data, args[4]);
        int prefix = data.position();
        data.putLong(size);
        text(data, digest);
        if (!space) data.putLong(1);
        long position = offset(transport.exchange(space ? 103 : BEGIN, Arrays.copyOf(data.array(), data.position())));
        if (position < 0 || position > size) throw new IOException();
        try (var file = Files.newInputStream(path)) {
            file.skipNBytes(position);
            while (position < size) {
                int length = (int) Math.min(BLOCK, size - position);
                data.position(prefix);
                data.putLong(position).putLong(length);
                if (file.readNBytes(data.array(), data.position(), length) != length) throw new IOException();
                position += length;
                if (offset(transport.exchange(space ? 104 : CHUNK, Arrays.copyOf(data.array(), data.position() + length)))
                        != position) throw new IOException();
            }
            if (file.read() != -1) throw new IOException();
        }
        if (transport.exchange(space ? 105 : FINISH, Arrays.copyOf(data.array(), prefix)).length != 0) throw new IOException();
        if (space) return digest;
        data.position(prefix);
        text(data, args[5]);
        if (transport.exchange(PROMOTE, Arrays.copyOf(data.array(), data.position())).length != 0) throw new IOException();
        return digest;
    }

    static byte[] frame(long id, int command, byte[] body) {
        return little(32 + body.length).putInt(PROTOCOL).putInt(command).putInt(0).putLong(0)
                .putInt(body.length).put(body).putLong(id).array();
    }

    static byte[] piece(long id, byte[] frame, int start) {
        int count = Math.min(1024, frame.length - start);
        return little(20 + count).putLong(id).putInt(frame.length).putInt(start).putInt(count)
                .put(frame, start, count).array();
    }

    static byte[] reply(long id, byte[] data) throws IOException {
        // The largest supported success reply is a length-prefixed space ID.
        if (data.length < 52 || data.length > 256) throw new IOException();
        var in = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        if (in.getLong() != id || in.getInt() != data.length - 20 || in.getInt() != 0
                || in.getInt() != data.length - 20 || in.getInt() != PROTOCOL) throw new IOException();
        int kind = in.getInt();
        if (in.getInt() != 0 || in.getLong() != 0 || in.getInt() != data.length - 52
                || in.getLong(data.length - 8) != id) throw new IOException();
        if (kind == 91) {
            byte[] text = "SPACE_PAYMENT_REFUSED".getBytes(StandardCharsets.US_ASCII);
            if (data.length == 60 + text.length && in.getLong(44) == text.length
                    && Arrays.equals(data, 52, data.length - 8, text, 0, text.length)) {
                throw new PaymentRefused(false);
            }
        }
        if (kind != REPLY) throw new IOException();
        return Arrays.copyOfRange(data, 44, data.length - 8);
    }

    static Transport transport(AetherCloudClient client, String[] args) {

        var pending = new java.util.concurrent.ConcurrentHashMap<Long, CompletableFuture<byte[]>>();
        var service = new ProfilePeer(client, UUID.fromString(args[0]), data -> {
            if (data.length < 8) return;
            var response = pending.get(ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).getLong());
            if (response != null) response.complete(data);
        });
        return (command, body) -> {
            long id = ProfileAccounts.RANDOM.nextLong(1, Long.MAX_VALUE);
            var result = new CompletableFuture<byte[]>();
            pending.put(id, result);
            try {
                var frame = frame(id, command, body);
                for (int start = 0; start < frame.length; start += 1024) {
                    service.send(piece(id, frame, start));
                    client.flush();
                }
                var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45);
                while (!result.isDone() && System.nanoTime() < deadline) {
                    client.flush();
                    Thread.sleep(20);
                }
                return reply(id, result.get(0, TimeUnit.MILLISECONDS));
            } finally {
                pending.remove(id);
            }
        };
    }

    static String manage(AetherCloudClient client, String operation, String[] args) throws Exception {
        var channel = transport(client, args);
        var data = little(512);
        String space = client.getUid() + "/" + args[1];
        if (operation.equals("space-create")) {
            text(data, args[1]);
            var reply = channel.exchange(100, Arrays.copyOf(data.array(), data.position()));
            data.clear();
            text(data, space);
            if (!Arrays.equals(reply, Arrays.copyOf(data.array(), data.position()))) throw new IOException();
            return space;
        }
        text(data, space);
        text(data, args[4].equals("--all") ? "" : args[4]);
        text(data, args[2]);
        text(data, args[3]);
        data.putLong(operation.equals("space-grant") ? 1 : 0);
        if (channel.exchange(102, Arrays.copyOf(data.array(), data.position())).length != 0) throw new IOException();
        return "ok";
    }
}
