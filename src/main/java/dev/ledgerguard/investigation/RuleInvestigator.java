package dev.ledgerguard.investigation;

import dev.ledgerguard.investigation.Finding.Action;
import dev.ledgerguard.investigation.Finding.Confidence;
import dev.ledgerguard.investigation.Finding.RootCause;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/** Plain rules. Runs without an API key, covers for the model when it is down, and is the baseline it must beat. */
@Component
class RuleInvestigator implements Investigator {
    @Override
    public String name() {
        return "rules";
    }

    @Override
    public Finding investigate(CaseFile file) {
        return switch (file.brk().type()) {
            case STATUS_MISMATCH -> {
                boolean awaiting = status(file).equals("UNKNOWN");
                yield awaiting
                        ? finding(file, "get_statement_lines", RootCause.LOST_BANK_RESPONSE, Action.MARK_SETTLED, Confidence.HIGH,
                        "The bank paid the full amount, but its response never reached us.")
                        : finding(file, "get_timeline", RootCause.UNCLEAR, Action.ESCALATE, Confidence.LOW,
                        "The bank paid this, but our payment is not awaiting an outcome.");
            }
            case MISSING_AT_BANK -> {
                boolean notFound = "NOT_FOUND".equals(file.call("inquire_bank").getFirst().get("result"))
                        // An unexplained debit for the same amount may be this payment under a garbled reference.
                        && file.call("find_unmatched_lines").isEmpty();
                yield notFound && status(file).equals("UNKNOWN")
                        ? finding(file, "inquire_bank", RootCause.NEVER_REACHED_BANK, Action.RELEASE_FUNDS, Confidence.HIGH,
                        "Neither the statement nor a live inquiry shows this payment, so the merchant's money is still held.")
                        : finding(file, "get_timeline", RootCause.UNCLEAR, Action.ESCALATE, Confidence.LOW,
                        "The statement omits this payment and other evidence does not explain why.");
            }
            case DUPLICATE_AT_BANK -> finding(file, "get_statement_lines", RootCause.BANK_DUPLICATE_PAYMENT,
                    Action.RAISE_BANK_DISPUTE, Confidence.HIGH, "The bank paid one instruction more than once.");
            case AMOUNT_MISMATCH -> finding(file, "get_statement_lines", RootCause.BANK_WRONG_AMOUNT,
                    Action.RAISE_BANK_DISPUTE, Confidence.HIGH, "The bank paid a different amount from the one instructed.");
            case MISSING_IN_LEDGER -> finding(file, "get_statement_lines", RootCause.UNRECOGNISED_BANK_DEBIT,
                    Action.ESCALATE, Confidence.MEDIUM, "The bank reports a debit that we never instructed.");
        };
    }

    private static String status(CaseFile file) {
        return file.call("get_payment").stream().map(row -> (String) row.get("status")).findFirst().orElse("NONE");
    }

    private static Finding finding(CaseFile file, String evidenceTool, RootCause cause, Action action,
                                   Confidence confidence, String summary) {
        List<String> evidence = file.call(evidenceTool).stream().map((Map<String, Object> row) -> (String) row.get("evidence_id")).toList();
        return new Finding(cause, action, confidence, summary, evidence);
    }
}
