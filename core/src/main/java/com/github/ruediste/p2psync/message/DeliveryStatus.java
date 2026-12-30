package com.github.ruediste.p2psync.message;

import java.time.Instant;

/** The state of the delivery of a pending message. Not persisted. */
public record DeliveryStatus(Instant lastAttempt, Instant nextAttempt, String lastError) {
}
