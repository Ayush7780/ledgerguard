package dev.ledgerguard.recon;

import java.util.UUID;

/** A disagreement between our books and the bank's statement. Amounts are null when that side has no record. */
public record Break(UUID id, UUID statementId, Type type, String reference, UUID paymentId,
                    Long ourAmount, Long bankAmount, String status) {
    public enum Type {
        /** The bank moved money we have no payment for. */
        MISSING_IN_LEDGER,
        /** We sent a payment, but the statement does not show it. */
        MISSING_AT_BANK,
        /** The bank paid the same reference more than once. */
        DUPLICATE_AT_BANK,
        AMOUNT_MISMATCH,
        /** The bank paid it, but we have not settled it. */
        STATUS_MISMATCH
    }
}
