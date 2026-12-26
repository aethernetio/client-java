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
        for (int index : new int[]{1, 2}) {
            if (!args[index].matches("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}")) throw new IllegalArgumentException();
        }
        if (operation.equals("hosting-deploy")) {
            int count = Integer.parseInt(args[3]);
            if (count < 1 || count > 16) throw new IllegalArgumentException();
        }
    }

    static byte[] request(String operation, String[] args, String nonce) {
        var body = new JsonObject();
        body.addProperty("op", operation.substring("hosting-".length()));
        body.addProperty("app", args[1]);
        if (operation.equals("hosting-deploy")) {
            body.addProperty("version", args[2]);
            body.addProperty("instances", Integer.parseInt(args[3]));
        } else {
            body.addProperty("deployment", args[2]);
        }
        return (nonce + body).getBytes(StandardCharsets.UTF_8);
    }

    static String response(byte[] reply, String nonce) throws IOException {
        if (reply.length <= 32 || reply.length > 4096 ||
                !Arrays.equals(reply, 0, 32, nonce.getBytes(StandardCharsets.US_ASCII), 0, 32)) {
            throw new IOException();
        }
        var body = JsonParser.parseString(new String(reply, 32, reply.length - 32, StandardCharsets.UTF_8))
                .getAsJsonObject();
        if (body.has("error") || !body.has("deployment") || !body.has("desired") || !body.has("generation")) throw new IOException();
        var result = new JsonObject();
        for (var field : new String[]{"deployment", "state", "version", "generation", "desired", "running"}) {
            if (body.has(field)) result.add(field, body.get(field));
        }
        return result.toString();
    }

    static String call(AetherCloudClient client, String operation, String[] args) throws Exception {
        var service = client.getMessageNode(UUID.fromString(args[0]));
        var nonce = HexFormat.of().formatHex(ProfileAccounts.RANDOM.generateSeed(16));
        var prefix = nonce.getBytes(StandardCharsets.US_ASCII);
        var result = new CompletableFuture<byte[]>();
        service.toConsumer(data -> {
            if (data.length > 32 && Arrays.equals(data, 0, 32, prefix, 0, 32)) result.complete(data);
        });
        service.send(request(operation, args, nonce));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!result.isDone() && System.nanoTime() < deadline) {
            client.flush();
            Thread.sleep(20);
        }
        String reply = response(result.get(0, TimeUnit.MILLISECONDS), nonce);
        var body = JsonParser.parseString(reply).getAsJsonObject();
        if (!operation.equals("hosting-deploy") && !args[2].equals(body.get("deployment").getAsString())) {
            throw new IOException();
        }
        if (operation.equals("hosting-status") && !body.has("state")) throw new IOException();
        return reply;
    }
}
