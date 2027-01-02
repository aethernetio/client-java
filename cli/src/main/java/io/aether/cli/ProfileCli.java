package io.aether.cli;

import io.aether.cloud.client.AetherCloudClient;
import io.aether.cloud.client.ClientStateInMemory;


import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.spec.ECGenParameterSpec;
import java.util.Arrays;
import java.util.UUID;

import static io.aether.cli.ProfileAccounts.*;

final class ProfileCli {
    record Profile(Selection selection, Grant grant) {}

    interface Session {
        String execute(ClientStateInMemory state, String operation, String[] parameters) throws Exception;
    }

    private final ProfileAccounts accounts;
    private final Session session;

    ProfileCli(ProfileAccounts accounts, Session session) {
        this.accounts = accounts;
        this.session = session;
    }

    static UUID uid(String value) {
        var uid = UUID.fromString(value);
        if (!uid.toString().equals(value) || uid.equals(new UUID(0, 0))
                || uid.equals(io.aether.StandardUUIDs.ROOT_UID)
                || uid.equals(io.aether.StandardUUIDs.ANONYMOUS_UID)
                || uid.equals(io.aether.StandardUUIDs.TEST_UID)) throw new IllegalArgumentException();
        return uid;
    }

    static String prepare(Path request, char[] password, String origin, UUID root, UUID uid, String kind)
            throws Exception {
        var generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(new ECGenParameterSpec("secp256r1"));
        var pair = generator.generateKeyPair();
        var publicKey = pair.getPublic().getEncoded();
        var selection = new Selection(origin, root, uid, kind, digest(publicKey), encode(publicKey),
                encode(pair.getPrivate().getEncoded()));
        ProfileVault.save(request, password, selection);
        return JSON.toJson(java.util.Map.of("recipient", selection.recipient(), "public_key", selection.publicKey()));
    }

    String importProfile(Path request, Path destination, char[] password, String ticket, Path browser) throws Exception {
        if (Files.exists(destination, java.nio.file.LinkOption.NOFOLLOW_LINKS)) throw new IOException();
        var selection = ProfileVault.load(request, password, Selection.class);
        var bytes = browser == null ? null : ProfileVault.browser(browser, selection, ticket);
        try {
            var grant = accounts.redeem(selection, ticket, bytes);
            var profile = new Profile(selection, grant);
            String identity = run(profile, selection.uid(), "login", new String[0]);
            ProfileVault.save(destination, password, profile);
            return identity;
        } finally {
            if (bytes != null) Arrays.fill(bytes, (byte) 0);
        }
    }

    String run(Profile profile, UUID expected, String operation, String[] parameters) throws Exception {
        var s = profile.selection();
        var g = profile.grant();
        if (!s.uid().equals(expected)) throw new IOException();
        int count = switch (operation) {
            case "login", "groups", "create-group", "parent", "credit-balance" -> 0;
            case "credit-terms", "credit-check", "credit-redeem", "credit-cancel" -> 1;
            case "credit-register" -> 2;
            case "credit-allowance" -> 3;
            case "credit-issue" -> 8;
            case "space-create", "hosting-workspace-create" -> 2;
            case "hosting-grant" -> 4;
            case "hosting-upload", "hosting-revoke" -> 3;
            case "space-grant", "space-revoke" -> 5;
            case "hosting-status", "hosting-stop", "hosting-restart" -> 3;
            case "hosting-deploy" -> parameters.length == 5 ? 5 : 4;
            case "credit-settle" -> 5;
            case "inbox-list" -> 1;
            case "inbox-delegate" -> 2;
            case "inbox-allow", "inbox-revoke", "inbox-clear" -> 3;
            case "credit-beneficiary" -> 3;
            case "publish" -> switch (parameters.length) {
                case 4, 5, 6 -> parameters.length;
                default -> throw new IllegalArgumentException();
            };
            default -> throw new IllegalArgumentException();
        };
        if (parameters.length != count) throw new IllegalArgumentException();
        if (operation.startsWith("hosting-")) ProfileHosting.validate(operation, parameters);
        if (operation.equals("publish")) ProfilePublish.validate(parameters);
        if (operation.startsWith("space-")) {
            uid(parameters[0]);
            if (!parameters[1].matches("[a-z0-9_-]{1,64}")) throw new IllegalArgumentException();
            if (!operation.equals("space-create")) {
                uid(parameters[2]);
                if (!parameters[3].matches("publish|view|download")
                        || !parameters[4].matches("[a-z0-9_-]{1,64}|--all")) throw new IllegalArgumentException();
            }
        }
        boolean paid = parameters.length == 5 && (operation.equals("publish") || operation.equals("hosting-deploy"));
        String authorization = operation.equals("parent") ? "login" : operation;
        if (operation.equals("credit-settle")) {
            authorization = parameters[0].equals("verify") ? "credit-check" : "credit-redeem";
        }
        accounts.authorize(s, g, authorization);
        byte[] bytes = decode(g.state());
        try {
            var state = ProfileState.decode(bytes, g.format(), expected, g.parent());
            try {
                return session.execute(state, operation, parameters);
            } catch (PaymentRefused refusal) {
                if (!paid) throw refusal;
                accounts.authorize(s, g, "credit-cancel");
                var restored = ProfileState.decode(bytes, g.format(), expected, g.parent());
                session.execute(restored, "credit-cancel", new String[]{parameters[4]});
                throw new PaymentRefused(true);
            }
        } finally {
            Arrays.fill(bytes, (byte) 0);
        }
    }

    static String connect(ClientStateInMemory state, String operation, String[] parameters) throws Exception {
        UUID expected = state.getUid();
        var client = new AetherCloudClient(state, "profile", server -> {
            try {
                return server.getIpAddress().getURI(io.aether.api.common.AetherCodec.TCP);
            } catch (IllegalStateException noTcp) {
                return null;
            }
        });
        try {
            var connection = client.connect();
            if (!connection.waitSuccessful(20_000) || !connection.isDone()) throw new IOException();
            if (!Boolean.TRUE.equals(client.verifyProfile(expected, state.getParentUid()).get(15_000))) {
                throw new IOException();
            }
            var pending = client.getClientGroups(expected);
            client.flush();
            var groups = pending.get(15_000);
            if (groups == null || !expected.equals(client.getUid())) throw new IOException();
            return switch (operation) {
                case "credit-settle" -> ServiceSettlement.execute(client, parameters);
                case "credit-beneficiary" -> CreditCli.execute(client, operation, parameters);
                case "credit-balance", "credit-terms", "credit-check", "credit-redeem", "credit-cancel",
                     "credit-register", "credit-allowance", "credit-issue" ->
                        CreditCli.execute(client, operation, parameters);
                case "inbox-list", "inbox-allow", "inbox-revoke", "inbox-clear", "inbox-delegate" ->
                        InboxCli.execute(client, operation, parameters);
                case "login" -> expected.toString();
                case "parent" -> state.getParentUid().toString();
                case "groups" -> JSON.toJson(groups);
                case "create-group" -> client.createAccessGroup().get(15_000).getId().toString();
                case "publish" -> ProfilePublish.publish(parameters, ProfilePublish.transport(client, parameters));
                case "space-create", "space-grant", "space-revoke" ->
                        ProfilePublish.manage(client, operation, parameters);
                case "hosting-workspace-create", "hosting-grant", "hosting-revoke", "hosting-upload" ->
                        ProfileHosting.call(client, operation, parameters);
                case "hosting-status", "hosting-stop", "hosting-restart", "hosting-deploy" ->
                        ProfileHosting.call(client, operation, parameters);
                default -> throw new IllegalArgumentException();
            };
        } finally {
            client.destroy(true).waitSuccessful(5000);
        }
    }

    static int mainCommand(String[] args) {
        char[] password = null;
        try {
            var cli = new ProfileCli(new ProfileAccounts(ProfileAccounts::https), ProfileCli::connect);
            var console = System.console();
            var stdin = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
            password = console == null ? stdin.readLine().toCharArray() : console.readPassword("Profile password: ");
            String result;
            if (args[1].equals("prepare") && args.length == 7) {
                result = prepare(Path.of(args[2]), password, args[3], uid(args[4]), uid(args[5]), args[6]);
            } else if (args[1].equals("import") && (args.length == 4 || args.length == 5)) {
                String ticket = console == null ? stdin.readLine() : new String(console.readPassword("Export ticket: "));
                result = cli.importProfile(Path.of(args[2]), Path.of(args[3]), password, ticket,
                        args.length == 5 ? Path.of(args[4]) : null);
            } else if (args.length >= 4) {
                var profile = ProfileVault.load(Path.of(args[2]), password, Profile.class);
                result = cli.run(profile, uid(args[3]), args[1], Arrays.copyOfRange(args, 4, args.length));
            } else {
                throw new IllegalArgumentException();
            }
            System.out.println(result);
            return 0;
        } catch (PaymentRefused refusal) {
            System.err.println(refusal.refunded ? "Service refused. Check cancelled." : "Service refused.");
            return 2;
        } catch (Exception | LinkageError e) {
            Throwable cause = e.getCause();
            System.err.println("Profile operation failed (" + e.getClass().getSimpleName()
                    + (cause == null ? "" : "/" + cause.getClass().getSimpleName()) + ").");
            return 1;
        } finally {
            if (password != null) Arrays.fill(password, '\0');
        }
    }
}
