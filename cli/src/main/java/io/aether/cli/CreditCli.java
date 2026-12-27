package io.aether.cli;

import io.aether.api.clientserverapi.CreditTerms;
import io.aether.cloud.client.AetherCloudClient;
import java.util.UUID;

final class CreditCli {
    private static UUID id(String value) {
        UUID id = UUID.fromString(value);
        if (!id.toString().equals(value) || id.equals(new UUID(0, 0))) throw new IllegalArgumentException();
        return id;
    }

    static String execute(AetherCloudClient client, String operation, String[] args) throws Exception {
        var credits = client.credits;
        var response = switch (operation) {
            case "credit-balance" -> credits.balance(client);
            case "credit-terms" -> credits.terms(client, ProfileCli.uid(args[0]));
            case "credit-beneficiary" -> credits.beneficiary(client, id(args[0]),
                    ProfileCli.uid(args[1]), ProfileCli.uid(args[2]));
            case "credit-register" -> credits.register(client, id(args[0]), ProfileCli.uid(args[1]));
            case "credit-allowance" -> credits.allowance(client, id(args[0]), ProfileCli.uid(args[1]),
                    Long.parseLong(args[2]));
            case "credit-issue" -> {
                var terms = new CreditTerms(ProfileCli.uid(args[4]), UUID.fromString(args[5]),
                        UUID.fromString(args[6]), Integer.parseInt(args[7]));
                yield credits.issue(client, id(args[0]), ProfileCli.uid(args[1]),
                        Long.parseLong(args[2]), Long.parseLong(args[3]), terms);
            }
            case "credit-check" -> credits.check(client, id(args[0]));
            case "credit-redeem" -> credits.redeem(client, id(args[0]));
            case "credit-cancel" -> credits.cancel(client, id(args[0]));
            default -> throw new IllegalArgumentException();
        };
        return ProfileAccounts.JSON.toJson(response);
    }
}
