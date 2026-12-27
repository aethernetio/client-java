package io.aether.cli;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.UUID;

import static io.aether.cli.ProfileAccounts.*;

public final class ProfileCheck {
    interface Attempt { void run() throws Exception; }

    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    private static void denied(Attempt task) {
        try {
            task.run();
            throw new AssertionError();
        } catch (Exception expected) {
            // Failure must precede the local session.
        }
    }

    static void browser(Path dir, String sdk) throws Exception {
        var request = dir.resolve("request");
        var profile = dir.resolve("profile");
        var file = dir.resolve("browser");
        var root = UUID.randomUUID();
        var uid = UUID.randomUUID();
        var password = encode(RANDOM.generateSeed(32)).toCharArray();
        String origin = "https://127.0.0.1:44443";
        var publicInfo = JsonParser.parseString(ProfileCli.prepare(request, password, origin, root, uid, "client"))
                .getAsJsonObject();
        publicInfo.addProperty("root", root.toString());
        publicInfo.addProperty("uid", uid.toString());
        var process = new ProcessBuilder("node", sdk).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try (var out = process.getOutputStream()) {
            out.write(publicInfo.toString().getBytes(StandardCharsets.UTF_8));
        }
        var bytes = process.getInputStream().readNBytes(MAX);
        check(process.waitFor() == 0);
        var fixture = JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
        var stateHash = fixture.get("state_sha256").getAsString();
        var encrypted = decode(fixture.get("file").getAsString());
        var ticket = fixture.get("ticket").getAsString();
        Files.write(file, encrypted);
        String grant = encode(RANDOM.generateSeed(32));
        var calls = new int[3];
        var accounts = new ProfileAccounts((host, action, body) -> {
            check(host.equals(origin));
            for (var field : new String[]{"root", "uid", "recipient", "public_key"})
                check(body.get(field).equals(publicInfo.get(field)));
            var rawKey = decode(body.get("public_key").getAsString());
            check(digest(rawKey).equals(body.get("recipient").getAsString()));
            var verifier = Signature.getInstance("SHA256withECDSAinP1363Format");
            verifier.initVerify(KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(rawKey)));
            String message = String.join("\n", ProfileState.WEB, action, root.toString(), uid.toString(),
                    body.get("recipient").getAsString());
            var reply = new JsonObject();
            for (var field : new String[]{"root", "uid", "recipient"}) reply.add(field, body.get(field));
            reply.addProperty("parent", root.toString());
            reply.addProperty("kind", "client");
            reply.addProperty("format", ProfileState.WEB);
            reply.addProperty("grant", grant);
            if (action.equals("redeem")) {
                if (calls[0]++ != 0 || !ticket.equals(body.get("ticket").getAsString())) throw new IOException();
                message += "\n" + ticket;
                reply.addProperty("state_sha256", stateHash);
            } else {
                if (calls[1] != 0 || !grant.equals(body.get("grant").getAsString())) throw new IOException();
                message += "\n" + grant + "\n" + body.get("nonce").getAsString() + "\n" + body.get("operation").getAsString();
                reply.add("nonce", body.get("nonce"));
                reply.add("operation", body.get("operation"));
                reply.addProperty("status", "active");
            }
            verifier.update(message.getBytes(StandardCharsets.UTF_8));
            check(verifier.verify(decode(body.get("signature").getAsString())));
            return reply;
        });
        var cli = new ProfileCli(accounts, (decoded, op, arguments) -> {
            calls[2]++;
            check(decoded.getUid().equals(uid) && decoded.getParentUid().equals(root));
            check(!decoded.toString().contains(decoded.getMasterKey().toString()));
            return decoded.getUid().toString();
        });
        var corrupted = encrypted.clone();
        corrupted[corrupted.length - 1] ^= 1;
        Files.write(file, corrupted);
        denied(() -> cli.importProfile(request, profile, password, ticket, file));
        check(calls[0] == 0 && !Files.exists(profile));
        Files.write(file, encrypted);
        check(cli.importProfile(request, profile, password, ticket, file).equals(uid.toString()));
        denied(() -> cli.importProfile(request, dir.resolve("replay"), password, ticket, file));
        denied(() -> ProfileVault.load(profile, encode(RANDOM.generateSeed(32)).toCharArray(), ProfileCli.Profile.class));
        var restored = ProfileVault.load(profile, password, ProfileCli.Profile.class);
        var state = decode(restored.grant().state());
        check(cli.run(restored, uid, "login", new String[0]).equals(uid.toString()));
        denied(() -> cli.run(restored, UUID.randomUUID(), "login", new String[0]));
        denied(() -> ProfileState.decode(state, ProfileState.WEB, UUID.randomUUID(), root));
        denied(() -> ProfileState.decode(state, ProfileState.WEB, uid, UUID.randomUUID()));
        denied(() -> ProfileState.decode(Arrays.copyOf(state, state.length + 1), ProfileState.WEB, uid, root));
        denied(() -> ProfileState.decode(Arrays.copyOf(state, state.length - 1), ProfileState.WEB, uid, root));
        denied(() -> ProfileState.decode(state, "unknown", uid, root));
        calls[1] = 1;
        denied(() -> cli.run(restored, uid, "groups", new String[0]));
        check(calls[2] == 2);
        denied(() -> ProfileVault.save(profile, password, restored));
        var raw = Files.readAllBytes(profile);
        raw[raw.length - 1] ^= 1;
        Files.write(profile, raw);
        denied(() -> ProfileVault.load(profile, password, ProfileCli.Profile.class));
        check(!Files.exists(dir.resolve("replay")));
        Arrays.fill(password, '\0');
    }

    static void services(Path dir) throws Exception {
        var file = dir.resolve("artifact");
        byte[] artifact = RANDOM.generateSeed(50000);
        Files.write(file, artifact);
        var arguments = new String[]{UUID.randomUUID().toString(), "fixture", "windows", "v1", file.toString(), "beta"};
        ProfilePublish.validate(arguments);
        var calls = new int[]{18, 19, 19, 20, 21};
        int[] step = {0};
        long[] position = {17};
        String digest = ProfilePublish.publish(arguments, (command, body) -> {
            check(command == calls[step[0]++]);
            var data = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN);
            for (String field : new String[]{"fixture", "", "windows", "v1"}) {
                var length = data.getLong();
                check(length == field.length());
                byte[] bytes = new byte[(int)length];
                data.get(bytes);
                check(field.equals(new String(bytes, StandardCharsets.UTF_8)));
            }
            if (command == 19) {
                check(data.getLong() == position[0]);
                int length = (int)data.getLong();
                check(length == data.remaining());
                check(Arrays.equals(artifact, (int)position[0], (int)position[0] + length,
                        body, data.position(), body.length));
                position[0] += length;
            }
            if (command == 18 || command == 19)
                return ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(position[0]).array();
            check(position[0] == artifact.length);
            return new byte[0];
        });
        check(step[0] == 5 && digest.equals(digest(artifact)));
        denied(() -> ProfilePublish.publish(arguments, (cmd, body) -> new byte[]{1}));
        var space = new String[]{arguments[0], UUID.randomUUID() + "/fixture", "v1", file.toString()};
        ProfilePublish.validate(space);
        var ops = new int[]{103, 104, 104, 105};
        step[0] = 0;
        position[0] = 0;
        check(ProfilePublish.publish(space, (command, body) -> {
            check(command == ops[step[0]++]);
            var data = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN);
            for (int n : new int[]{1, 2}) {
                int len = (int)data.getLong();
                var value = new byte[len];
                data.get(value);
                check(space[n].equals(new String(value, StandardCharsets.UTF_8)));
            }
            if (command == 105) {
                check(position[0] == artifact.length && !data.hasRemaining());
                return new byte[0];
            }
            if (command == 103) {
                check(data.getLong() == artifact.length && data.getLong() == 64 && data.remaining() == 64);
                check(digest.equals(new String(body, data.position(), data.remaining(), StandardCharsets.US_ASCII)));
            } else {
                check(data.getLong() == position[0]);
                int count = (int)data.getLong();
                check(data.remaining() == count);
                position[0] += count;
            }
            return ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(position[0]).array();
        }).equals(digest));
        check(step[0] == ops.length);
        var frame = ProfilePublish.frame(7, 90, new byte[8]);
        var piece = ProfilePublish.piece(7, frame, 0);
        check(ProfilePublish.reply(7, piece).length == 8);
        denied(() -> ProfilePublish.reply(8, piece));
        var epoch = new byte[16];
        epoch[0] = 1;
        for (int length : new int[]{1, 127, 128, 255, 256, 1024, 65535, 65536, 131072}) {
            var payload = new byte[length];
            payload[length - 1] = 1;
            var wire = ProfilePeer.pack(payload, epoch, 1);
            check(java.util.Arrays.equals(ProfilePeer.unpack(wire), payload));
            check(ProfilePeer.unpack(java.util.Arrays.copyOf(wire, wire.length - 1)) == null);
            wire[wire.length - 1] = 1;
            check(ProfilePeer.unpack(wire) == null);
        }
        check(ProfilePeer.unpack(ProfilePeer.pack(new byte[1], epoch, 0)) == null);
        var nonce = "0123456789abcdef0123456789abcdef";
        var reply = (nonce + "{\"deployment\":\"d-test\",\"desired\":1,\"generation\":1}").getBytes(StandardCharsets.UTF_8);
        check(ProfileHosting.response(reply, nonce).get("deployment").getAsString().equals("d-test"));
        denied(() -> ProfileHosting.response(reply, "0".repeat(32)));
        var request = ProfileHosting.deploymentRequest("hosting-deploy", new String[]{arguments[0], "fixture", "v1", "1"});
        check(request.toString().equals( "{\"op\":\"deploy\",\"app\":\"fixture\",\"version\":\"v1\",\"instances\":1}"));
    }

    public static void main(String[] args) throws Exception {
        Path dir = Files.createTempDirectory(Path.of("."), "profile-test-");
        try {
            browser(dir, args[0]);
            System.out.println("PASS SDK export, import, re-open, mismatch, replay, corruption and revocation");
            services(dir);
            System.out.println("PASS synthetic Distribution and Hosting exchanges");
        } finally {
            try (var files = Files.list(dir)) {
                for (var file : files.toList()) Files.delete(file);
            }
            Files.delete(dir);
        }
    }
}
