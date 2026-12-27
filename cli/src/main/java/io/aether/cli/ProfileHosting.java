package io.aether.cli;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.aether.cloud.client.AetherCloudClient;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

final class ProfileHosting {
    static void validate(String operation, String[] args) {
        ProfileCli.uid(args[0]);
        if (!args[1].matches("[a-z][a-z0-9-]{0,47}")) throw new IllegalArgumentException();
        if (operation.equals("hosting-workspace-create")) return;
        if (operation.equals("hosting-upload")) {
            if (!java.nio.file.Files.isRegularFile(java.nio.file.Path.of(args[2]))) throw new IllegalArgumentException();
            return;
        }
        if (operation.equals("hosting-grant") || operation.equals("hosting-revoke")) {
            ProfileCli.uid(args[2]);
            if (operation.equals("hosting-grant") && !args[3].matches("operator|viewer|uploader")) {
                throw new IllegalArgumentException();
            }
            return;
        }
        if (!args[2].matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}")) throw new IllegalArgumentException();
        if (operation.equals("hosting-deploy")) {
            if (args.length == 5) ProfileCli.uid(args[4]);
            int count = Integer.parseInt(args[3]);
            if (count < 1 || count > 16) throw new IllegalArgumentException();
        }
    }

    static JsonObject deploymentRequest(String operation, String[] args) {
        var body = new JsonObject();
        body.addProperty("op", operation.substring("hosting-".length()));
        body.addProperty("app", args[1]);
        if (operation.equals("hosting-deploy")) {
            body.addProperty("version", args[2]);
            body.addProperty("instances", Integer.parseInt(args[3]));
            if (args.length == 5) body.addProperty("check", args[4]);
        } else {
            body.addProperty("deployment", args[2]);
        }
        return body;
    }

    private static String status(JsonObject body) throws IOException {
        if (!body.has("deployment") || !body.has("desired") || !body.has("generation")) throw new IOException();
        var result = new JsonObject();
        for (var field : new String[]{"deployment", "state", "version", "generation", "desired", "running"}) {
            if (body.has(field)) result.add(field, body.get(field));
        }
        return result.toString();
    }

    static JsonObject response(byte[] reply, String nonce) throws IOException {
        if (reply.length <= 32 || reply.length > 4096 ||
                !Arrays.equals(reply, 0, 32, nonce.getBytes(StandardCharsets.US_ASCII), 0, 32)) {
            throw new IOException();
        }
        var body = JsonParser.parseString(new String(reply, 32, reply.length - 32, StandardCharsets.UTF_8))
                .getAsJsonObject();
        if (body.has("error")) {
            if ("payment_refused".equals(body.get("error").getAsString())) throw new PaymentRefused(false);
            throw new IOException();
        }
        return body;
    }

    private record Pending(String nonce, CompletableFuture<byte[]> result) {}

    private static final class Connection {
        final AetherCloudClient client;
        final ProfilePeer service;
        private volatile Pending pending;
        private final boolean nativeLink = Boolean.getBoolean("aether.profile.hostingNative");

        Connection(AetherCloudClient client, String uid) {
            this.client = client;
            service = new ProfilePeer(client, UUID.fromString(uid), data -> {
                if (nativeLink) data = HostingFragments.reply(data);
                if (data == null) return;
                var request = pending;
                if (request != null && data.length > 32 && Arrays.equals(data, 0, 32,
                        request.nonce().getBytes(StandardCharsets.US_ASCII), 0, 32)) {
                    request.result().complete(data);
                }
            });
        }

        JsonObject exchange(JsonObject body) throws Exception {
            var nonce = body.has("check") ? body.get("check").getAsString().replace("-", "")
                    : HexFormat.of().formatHex(ProfileAccounts.RANDOM.generateSeed(16));
            var result = new CompletableFuture<byte[]>();
            pending = new Pending(nonce, result);
            var data = (nonce + body).getBytes(StandardCharsets.UTF_8);
            String op = body.get("op").getAsString();
            boolean retry = nativeLink && (op.startsWith("upload-") || op.equals("status"));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(body.has("check") ? 65 : 30);
            long nextSend = 0;
            while (!result.isDone() && System.nanoTime() < deadline) {
                if (nextSend == 0 || retry && System.nanoTime() >= nextSend) {
                    if (nativeLink) HostingFragments.send(data, service::send);
                    else service.send(data);
                    nextSend = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                }
                client.flush();
                Thread.sleep(20);
            }
            return response(result.get(0, TimeUnit.MILLISECONDS), nonce);
        }
    }

    private static String upload(Connection connection, String app, String file) throws Exception {
        var path = java.nio.file.Path.of(file);
        long size = java.nio.file.Files.size(path);
        if (size <= 4 || size > 128 * 1024 * 1024) throw new IOException();
        var digest = java.security.MessageDigest.getInstance("SHA-256");
        try (var stream = new java.security.DigestInputStream(java.nio.file.Files.newInputStream(path), digest)) {
            stream.transferTo(java.io.OutputStream.nullOutputStream());
        }
        var hash = HexFormat.of().formatHex(digest.digest());
        var body = new JsonObject();
        body.addProperty("app", app);
        body.addProperty("size", size);
        body.addProperty("sha256", hash);
        body.addProperty("op", "upload-chunk");
        try (var stream = java.nio.file.Files.newInputStream(path)) {
            for (long offset = 0; offset < size;) {
                var bytes = stream.readNBytes((int) Math.min(8 * 1024, size - offset));
                if (bytes.length == 0) throw new IOException();
                body.addProperty("offset", offset);
                body.addProperty("data", java.util.Base64.getEncoder().encodeToString(bytes));
                long ack = connection.exchange(body).get("offset").getAsLong();
                if (ack < offset + bytes.length || ack > size) throw new IOException();
                stream.skipNBytes(ack - offset - bytes.length);
                offset = ack;
            }
        }
        body.remove("data");
        body.remove("offset");
        body.addProperty("op", "upload-finish");
        var version = connection.exchange(body).get("version").getAsString();
        if (!version.equals("v-" + hash.substring(0, 62))) throw new IOException();
        return version;
    }

    static String call(AetherCloudClient client, String operation, String[] args) throws Exception {
        var connection = new Connection(client, args[0]);
        if (operation.equals("hosting-upload")) return upload(connection, args[1], args[2]);
        var body = new JsonObject();
        body.addProperty("app", args[1]);
        if (operation.equals("hosting-workspace-create")) {
            body.addProperty("op", "workspace-create");
            var reply = connection.exchange(body);
            if (!client.getUid().toString().equals(reply.get("owner").getAsString())
                    || !args[1].equals(reply.get("app").getAsString())) throw new IOException();
            return args[1];
        }
        if (operation.equals("hosting-grant") || operation.equals("hosting-revoke")) {
            boolean grant = operation.equals("hosting-grant");
            body.addProperty("op", grant ? "workspace-grant" : "workspace-revoke");
            body.addProperty("subject", args[2]);
            if (grant) body.addProperty("role", args[3]);
            var reply = connection.exchange(body);
            if (!args[1].equals(reply.get("app").getAsString()) || !args[2].equals(reply.get("subject").getAsString())
                    || !(grant ? args[3].equals(reply.get("role").getAsString()) : reply.get("role").isJsonNull())) {
                throw new IOException();
            }
            return "ok";
        }
        var reply = connection.exchange(deploymentRequest(operation, args));
        if (!operation.equals("hosting-deploy") && !args[2].equals(reply.get("deployment").getAsString())
                || operation.equals("hosting-status") && !reply.has("state")) throw new IOException();
        return status(reply);
    }
}
