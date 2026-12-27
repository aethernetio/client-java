package io.aether.cli;

import java.io.IOException;

/** A terminal refusal is distinct from an unknown outcome after a lost response. */
final class PaymentRefused extends IOException {
    final boolean refunded;

    PaymentRefused(boolean refunded) {
        this.refunded = refunded;
    }
}
