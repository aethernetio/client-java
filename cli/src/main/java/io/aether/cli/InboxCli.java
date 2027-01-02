package io.aether.cli;

import io.aether.cloud.client.AetherCloudClient;
import java.util.UUID;

final class InboxCli {
    static String execute(AetherCloudClient client, String operation, String[] args) throws Exception {
        var receiver = ProfileCli.uid(args[0]);
        var action = operation.substring("inbox-".length());
        var source = new UUID(0, 0);
        var scope = "";
        int depth = -1;
        if (action.equals("delegate")) {
            depth = Integer.parseInt(args[1]);
            if (depth < -1 || depth > 63) throw new IllegalArgumentException("Invalid Inbox depth");
        } else if (!action.equals("list")) {
            scope = args[1];
            if (!scope.matches("uid|tree|all")) throw new IllegalArgumentException("Invalid Inbox scope");
            if (!scope.equals("all")) source = ProfileCli.uid(args[2]);
            else if (!args[2].equals("-")) throw new IllegalArgumentException("Expected '-' for scope all");
        }
        return ProfileAccounts.JSON.toJson(client.credits.inbox(client, receiver, action, scope, source, depth));
    }
}
