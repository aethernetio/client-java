package io.aether.cli;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;

final class ProfileAccounts {
    static final Gson JSON = new Gson();
    static final SecureRandom RANDOM = new SecureRandom();
    static final int MAX = 2 * ProfileState.LIMIT;

    record Selection(String origin, UUID root, UUID uid, String kind, String recipient,
                     String publicKey, String privateKey) {
        @Override
        public String toString() {
            return "Selection[uid=" + uid + ", kind=" + kind + "]";
        }

        Selection {
            URI uri = URI.create(origin);
            if (!"https".equals(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null
                    || !origin.equals("https://" + uri.getRawAuthority())
                    || !switch (kind) {
                        case "root" -> root.equals(uid);
                        case "client", "automation" -> !root.equals(uid);
                        default -> false;
                    }) throw new IllegalArgumentException();
        }
    }

    record Grant(String grant, UUID parent, String format, String state) {
        @Override
        public String toString() {
            return "Grant[format=" + format + "]";
        }
    }

    interface Exchange {
        JsonObject post(String origin, String path, JsonObject request) throws Exception;
    }

    static JsonObject https(String origin, String path, JsonObject request) throws Exception {
        var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        var http = HttpRequest.newBuilder(URI.create(origin + "/v1/exports/" + path))
                .timeout(Duration.ofSeconds(20)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.toJson(request))).build();
        var response = client.send(http, HttpResponse.BodyHandlers.ofInputStream());
        try (var stream = response.body()) {
            if (response.statusCode() != 200) throw new IOException();
            var bytes = stream.readNBytes(MAX + 1);
            if (bytes.length > MAX) throw new IOException();
            return JsonParser.parseString(new String(bytes, StandardCharsets.UTF_8)).getAsJsonObject();
        }
    }

    static String encode(byte[] value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }

    static byte[] decode(String value) {
        var bytes = Base64.getUrlDecoder().decode(value);
        if (!encode(bytes).equals(value)) throw new IllegalArgumentException();
        return bytes;
    }

    static String digest(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private final Exchange exchange;

    ProfileAccounts(Exchange exchange) {
        this.exchange = exchange;
    }

    private JsonObject request(Selection s, String action, String... fields) throws Exception {
        var request = new JsonObject();
        request.addProperty("root", s.root.toString());
        request.addProperty("uid", s.uid.toString());
        request.addProperty("recipient", s.recipient);
        request.addProperty("public_key", s.publicKey);
        var message = String.join("\n", ProfileState.WEB, action, s.root.toString(), s.uid.toString(), s.recipient);
        var signature = Signature.getInstance("SHA256withECDSAinP1363Format");
        signature.initSign(KeyFactory.getInstance("EC").generatePrivate(new PKCS8EncodedKeySpec(decode(s.privateKey))));
        signature.update((message + "\n" + String.join("\n", fields)).getBytes(StandardCharsets.UTF_8));
        request.addProperty("signature", encode(signature.sign()));
        return request;
    }

    private JsonObject call(Selection s, String action, JsonObject request) throws Exception {
        var reply = exchange.post(s.origin, action, request);
        for (String key : new String[]{"root", "uid", "recipient"}) {
            if (!request.get(key).equals(reply.get(key))) throw new IOException();
        }
        if (!s.kind.equals(reply.get("kind").getAsString())) throw new IOException();
        return reply;
    }

    Grant redeem(Selection s, String ticket, byte[] browserState) throws Exception {
        if (decode(ticket).length != 32) throw new IOException();
        var request = request(s, "redeem", ticket);
        request.addProperty("ticket", ticket);
        var reply = call(s, "redeem", request);
        var format = reply.get("format").getAsString();
        var parent = UUID.fromString(reply.get("parent").getAsString());
        var grant = reply.get("grant").getAsString();
        if (decode(grant).length != 32 || parent.equals(s.uid)) throw new IOException();
        if (browserState != null) {
            if (!s.kind.equals("client") || !s.root.equals(parent) || !format.equals(ProfileState.WEB) || reply.has("state")
                    || !digest(browserState).equals(reply.get("state_sha256").getAsString())) throw new IOException();
            return new Grant(grant, parent, format, encode(browserState));
        }
        if (reply.has("state_sha256") || !format.equals(ProfileState.WEB)) throw new IOException();
        return new Grant(grant, parent, format, reply.get("state").getAsString());
    }

    void authorize(Selection s, Grant g, String operation) throws Exception {
        String nonce = encode(RANDOM.generateSeed(32));
        var request = request(s, "authorize", g.grant, nonce, operation);
        request.addProperty("grant", g.grant);
        request.addProperty("nonce", nonce);
        request.addProperty("operation", operation);
        var reply = call(s, "authorize", request);
        for (String key : new String[]{"grant", "nonce", "operation"}) {
            if (!request.get(key).equals(reply.get(key))) throw new IOException();
        }
        if (!"active".equals(reply.get("status").getAsString())
                || !g.parent.toString().equals(reply.get("parent").getAsString())
                || !g.format.equals(reply.get("format").getAsString())) throw new IOException();
    }
}
