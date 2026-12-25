package dev.ledgerguard.investigation;

import java.util.List;

/** What an investigator concluded. It is only ever a proposal: a person approves it and Java code carries it out. */
public record Finding(RootCause rootCause, Action action, Confidence confidence, String summary, List<String> evidence) {
    public enum RootCause {
        LOST_BANK_RESPONSE, NEVER_REACHED_BANK, BANK_DUPLICATE_PAYMENT, BANK_WRONG_AMOUNT, UNRECOGNISED_BANK_DEBIT,
        BANK_FEE_DEDUCTED, BANK_REVERSED, SPLIT_PAYMENT, GARBLED_REFERENCE, STATEMENT_CUTOFF, UNCLEAR
    }

    public enum Action {
        /** Settle the payment: the bank did pay it. */
        MARK_SETTLED,
        /** Fail the payment and return the held money to the merchant. */
        RELEASE_FUNDS,
        /** Ask the bank to correct its side. Moves no money here. */
        RAISE_BANK_DISPUTE,
        /** Hand over to a person. Moves no money. */
        ESCALATE
    }

    public enum Confidence { LOW, MEDIUM, HIGH }
}
