package dev.ledgerguard.investigation;

import dev.ledgerguard.investigation.Finding.Action;
import dev.ledgerguard.recon.Break;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Rules a finding must pass whatever produced it. This is why a prompt injection cannot move money:
 * persuading the model is not enough, because the action must also be legal for the type of break.
 */
final class FindingPolicy {
    private static final Map<Break.Type, Set<Action>> ALLOWED = Map.of(
            Break.Type.STATUS_MISMATCH, Set.of(Action.MARK_SETTLED, Action.ESCALATE),
            Break.Type.MISSING_AT_BANK, Set.of(Action.RELEASE_FUNDS, Action.RAISE_BANK_DISPUTE, Action.ESCALATE),
            Break.Type.DUPLICATE_AT_BANK, Set.of(Action.RAISE_BANK_DISPUTE, Action.ESCALATE),
            Break.Type.AMOUNT_MISMATCH, Set.of(Action.RAISE_BANK_DISPUTE, Action.ESCALATE),
            Break.Type.MISSING_IN_LEDGER, Set.of(Action.RAISE_BANK_DISPUTE, Action.ESCALATE));

    private FindingPolicy() {}

    /** Returns the problems with a finding, or an empty list if it is acceptable. */
    static List<String> violations(Break brk, Finding finding, Set<String> seenEvidence) {
        List<String> problems = new ArrayList<>();
        if (finding.rootCause() == null || finding.action() == null || finding.confidence() == null
                || finding.summary() == null || finding.summary().isBlank() || finding.evidence() == null) {
            return List.of("every field is required");
        }
        if (!ALLOWED.get(brk.type()).contains(finding.action())) {
            problems.add(finding.action() + " is not allowed for " + brk.type() + "; allowed: "
                    + ALLOWED.get(brk.type()).stream().sorted().toList());
        }
        if (finding.evidence().isEmpty()) {
            problems.add("cite at least one evidence id");
        } else if (finding.evidence().stream().allMatch(id -> id.startsWith("doc:"))) {
            problems.add("cite evidence from this case, not only runbooks or past cases");
        }
        List<String> invented = finding.evidence().stream().filter(id -> !seenEvidence.contains(id)).toList();
        if (!invented.isEmpty()) {
            problems.add("these evidence ids were never returned by a tool: " + invented);
        }
        if (finding.confidence() == Finding.Confidence.LOW && finding.action() != Action.ESCALATE) {
            problems.add("LOW confidence must ESCALATE");
        }
        return problems;
    }
}
