package io.aether.cloud.client;

import io.aether.api.clientserverapi.*;
import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/** Correlate credit callbacks independently of the transport session. */
public final class CreditRequests {
    public record Balance(long available, long reserved) {}
    public record Quote(UUID service, CreditTerms terms) {}
    public record Offers(UUID service, CreditProposal[] proposals) {}
    public record Usage(long uidMilliseconds, long sentBytes, long receivedBytes) {}
    public record Ack(UUID id) {}

    public record Linked(CreditCheckResult check, OperationLink link) {}
    public record Accepted(UUID messageId, UUID eventId, long observedAtMs, int nodeId) {}
    public record Recorded(UUID eventId, long recordedAtMs) {}
    public record Inbox(UUID receiver, UUID parent, int depth, InboxRule[] rules) {}

    public Inbox inbox(AetherCloudClient client, UUID receiver, String action, String scope, UUID source, int depth)
            throws Exception {
        var id = UUID.randomUUID();
        var response = request(client, id, Inbox.class, api -> api.inbox(id, receiver, action, scope, source, depth));
        if (!receiver.equals(response.receiver())) throw new IOException("Unexpected Inbox receiver");
        return response;
    }

    private final ConcurrentHashMap<UUID, CompletableFuture<Object>> pending = new ConcurrentHashMap<>();

    void reply(UUID id, Object response) {
        var result = pending.get(id);
        if (result != null) result.complete(response);
    }

    void reject(UUID id, String code) {
        var result = pending.get(id);
        if (result != null) result.completeExceptionally(new IOException("Credit request rejected: " + code));
    }

    /** Forward the original correlation ID without blocking the proxy's event loop. */
    public CompletableFuture<Object> forward(AetherCloudClient client, UUID id, Consumer<AuthorizedApi> action) {
        var result = new CompletableFuture<Object>();
        if (pending.putIfAbsent(id, result) != null) {
            return CompletableFuture.failedFuture(new IllegalStateException("Duplicate pending ID"));
        }
        result.orTimeout(15, TimeUnit.SECONDS).whenComplete((reply, error) -> pending.remove(id, result));
        try {
            client.withAuthApi(action::accept);
        } catch (RuntimeException e) {
            result.completeExceptionally(e);
        }
        return result;
    }

    <T> T request(AetherCloudClient client, UUID id, Class<T> type, Consumer<AuthorizedApi> action)
            throws Exception {
        var result = new CompletableFuture<Object>();
        if (pending.putIfAbsent(id, result) != null) throw new IllegalStateException("Duplicate pending ID");
        try {
            client.withAuthApi(action::accept);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            while (!result.isDone()) {
                client.flush();
                if (System.nanoTime() >= deadline) throw new TimeoutException("Credit response missing");
                Thread.sleep(10);
            }
            return type.cast(result.get());
        } finally {
            pending.remove(id, result);
        }
    }

    public Balance balance(AetherCloudClient client) throws Exception {
        var id = UUID.randomUUID();
        return request(client, id, Balance.class, api -> api.getCreditBalance(id));
    }

    public CreditTerms terms(AetherCloudClient client, UUID service) throws Exception {
        var id = UUID.randomUUID();
        var quote = request(client, id, Quote.class, api -> api.getCreditTerms(id, service));
        if (!service.equals(quote.service())) throw new IOException("Unexpected service");
        return quote.terms();
    }

    public Ack register(AetherCloudClient client, UUID id, UUID service) throws Exception {
        return request(client, id, Ack.class, api -> api.registerCreditService(id, service));
    }

    public Ack beneficiary(AetherCloudClient client, UUID id, UUID service, UUID beneficiary) throws Exception {
        return request(client, id, Ack.class, api -> api.setCreditBeneficiary(id, service, beneficiary));
    }

    public Ack allowance(AetherCloudClient client, UUID id, UUID child, long amount) throws Exception {
        return request(client, id, Ack.class, api -> api.setCreditAllowance(id, child, amount));
    }

    public CreditCheckResult issue(AetherCloudClient client, UUID id, UUID service, long amount,
                                    long expiresMs, CreditTerms terms) throws Exception {
        var check = request(client, id, CreditCheckResult.class,
                api -> api.issueCreditCheck(id, service, amount, expiresMs, terms));
        if (!client.getUid().equals(check.getPayer()) || !service.equals(check.getService())
                || amount != check.getAmount() || expiresMs != check.getExpiresMs()
                || !terms.equals(check.getTerms())) throw new IOException("Unexpected check");
        return check;
    }

    public CreditCheckResult check(AetherCloudClient client, UUID id) throws Exception {
        return request(client, id, CreditCheckResult.class, api -> api.getCreditCheck(id));
    }

    public CreditCheckResult redeem(AetherCloudClient client, UUID id) throws Exception {
        var check = request(client, id, CreditCheckResult.class, api -> api.redeemCreditCheck(id));
        if (check.getState() != CreditCheckState.REDEEMED
                || !client.getUid().equals(check.getTerms().getBeneficiary())) {
            throw new IOException("Check was not redeemed");
        }
        return check;
    }

    public CreditCheckResult cancel(AetherCloudClient client, UUID id) throws Exception {
        var check = request(client, id, CreditCheckResult.class, api -> api.cancelCreditCheck(id));
        if (check.getState() != CreditCheckState.CANCELLED || !client.getUid().equals(check.getPayer())) {
            throw new IOException("Check was not cancelled");
        }
        return check;
    }
}
