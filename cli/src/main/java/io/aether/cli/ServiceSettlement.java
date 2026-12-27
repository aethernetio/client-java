package io.aether.cli;

import io.aether.api.clientserverapi.CreditCheckResult;
import io.aether.api.clientserverapi.CreditCheckState;
import io.aether.cloud.client.AetherCloudClient;

import java.io.IOException;
import java.util.UUID;

/** The service beneficiary can inspect and settle a check, without handling service payloads. */
final class ServiceSettlement {
    static String execute(AetherCloudClient client, String[] arguments) throws Exception {
        var operation = arguments[0];
        var id = ProfileCli.uid(arguments[1]);
        var payer = ProfileCli.uid(arguments[2]);
        var service = ProfileCli.uid(arguments[3]);
        long price = Long.parseLong(arguments[4]);
        if (price <= 0 || !operation.matches("verify|recover")) throw new IOException();
        var check = client.credits.check(client, id);
        if (!matches(check, client.getUid(), payer, service, price)) return "REJECTED";
        if (check.getState() == CreditCheckState.REDEEMED) {
            return operation.equals("recover") ? "REDEEMED" : "REJECTED";
        }
        if (check.getState() != CreditCheckState.OPEN) return "REJECTED";
        if (operation.equals("verify")) return "OPEN";
        var result = client.credits.redeem(client, id);
        if (!matches(result, client.getUid(), payer, service, price)) throw new IOException();
        return "REDEEMED";
    }

    private static boolean matches(CreditCheckResult check, UUID beneficiary, UUID payer, UUID service, long amount) {
        return check.getAmount() == amount && payer.equals(check.getPayer()) && service.equals(check.getService())
                && beneficiary.equals(check.getTerms().getBeneficiary()) && check.getCommission() == 0
                && check.getTerms().getBasisPoints() == 0;
    }
}
