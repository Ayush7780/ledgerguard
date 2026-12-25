package dev.ledgerguard.payment;

import java.time.Instant;
import java.util.UUID;

public record Payment(UUID id, UUID merchantAccountId, String bankReference, String beneficiary,
                      long amount, Status status, Instant createdAt) {
    /** UNKNOWN is a real state: the bank did not answer, so we neither settle nor refund. */
    public enum Status { PENDING, SUBMITTED, UNKNOWN, SETTLED, FAILED }
}
