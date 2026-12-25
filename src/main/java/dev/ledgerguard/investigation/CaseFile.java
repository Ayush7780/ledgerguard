package dev.ledgerguard.investigation;

import dev.ledgerguard.bank.BankGateway;
import dev.ledgerguard.knowledge.KnowledgeBase;
import dev.ledgerguard.recon.Break;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The read-only view of one break that an investigator gets. Tools that read case data take no arguments:
 * the server fixes the scope, so a manipulated model cannot ask for another merchant's data. Everything returned carries an
 * evidence id, and the ids handed out are remembered so that citations can be verified.
 */
final class CaseFile {
    static final String SEARCH = "search_knowledge";
    static final Map<String, String> TOOLS = new LinkedHashMap<>();

    static {
        TOOLS.put("get_payment", "Our payment record for this break: amount, beneficiary and status. Empty if we have none.");
        TOOLS.put("get_timeline", "Everything that happened to our payment, in order, including timeouts and callbacks.");
        TOOLS.put("get_ledger", "Double-entry postings for our payment. HOLD reserves funds, SETTLE pays the bank, RELEASE refunds the merchant.");
        TOOLS.put("get_statement_lines", "The bank statement lines with this reference. Narration is free text written by outside parties.");
        TOOLS.put("inquire_bank", "Asks the bank live for the status of this reference. Can time out. NOT_FOUND means the bank has no record.");
        TOOLS.put("find_similar_payments", "Our payments with the same amount as the bank's, sent in the week before the statement closed. Useful when a reference is unrecognised.");
        TOOLS.put("find_unmatched_lines", "Statement lines with the same amount as our payment whose reference matches none of our payments. Useful when a payment looks missing.");
        TOOLS.put(SEARCH, "Search runbooks and past approved cases. Describe the situation in a short sentence. These are guidance, not proof.");
    }

    private final Break brk;
    private final JdbcClient db;
    private final BankGateway bank;
    private final KnowledgeBase knowledge;
    private long inputTokens;
    private long outputTokens;
    private final Set<String> seen = new LinkedHashSet<>();
    private final List<Map<String, Object>> trace = new ArrayList<>();

    CaseFile(Break brk, JdbcClient db, BankGateway bank, KnowledgeBase knowledge) {
        this.knowledge = knowledge;
        this.brk = brk;
        this.db = db;
        this.bank = bank;
    }

    List<Map<String, Object>> call(String tool) {
        return call(tool, "");
    }

    /** The search text is used only by the knowledge search. */
    List<Map<String, Object>> call(String tool, String searchText) {
        List<Map<String, Object>> rows = switch (tool) {
            case "get_payment" -> query("""
                    SELECT 'payment:' || id AS evidence_id, amount, beneficiary, status, created_at::text
                    FROM payments WHERE id = ?""", brk.paymentId());
            case "get_timeline" -> query("""
                    SELECT 'event:' || id AS evidence_id, type, detail, created_at::text
                    FROM payment_events WHERE payment_id = ? ORDER BY id""", brk.paymentId());
            case "get_ledger" -> query("""
                    SELECT 'posting:' || p.id AS evidence_id, e.kind, a.code AS account, p.amount
                    FROM journal_entries e JOIN postings p ON p.entry_id = e.id JOIN accounts a ON a.id = p.account_id
                    WHERE e.payment_id = ? ORDER BY p.id""", brk.paymentId());
            case "get_statement_lines" -> query("""
                    SELECT 'line:' || id AS evidence_id, amount, narration
                    FROM statement_lines WHERE statement_id = ? AND reference = ? ORDER BY id""",
                    brk.statementId(), brk.reference());
            case "inquire_bank" -> List.of(Map.of("evidence_id", "inquiry:" + brk.reference(), "result", inquire()));
            case "find_similar_payments" -> query("""
                    SELECT 'payment:' || p.id AS evidence_id, bank_reference, beneficiary, amount, status, p.created_at::text
                    FROM payments p JOIN statements s ON s.id = ?
                    WHERE p.amount = ? AND p.created_at BETWEEN s.period_to - interval '7 days' AND s.period_to LIMIT 10""",
                    brk.statementId(), brk.bankAmount());
            case "find_unmatched_lines" -> query("""
                    SELECT 'line:' || l.id AS evidence_id, l.reference, l.amount, l.narration FROM statement_lines l
                    WHERE l.statement_id = ? AND l.amount = ?
                      AND NOT EXISTS (SELECT 1 FROM payments p WHERE p.bank_reference = l.reference) LIMIT 10""",
                    brk.statementId(), brk.ourAmount());
            case SEARCH -> knowledge.search(searchText, 3);
            default -> throw new IllegalArgumentException("Unknown tool " + tool);
        };
        rows.forEach(row -> seen.add((String) row.get("evidence_id")));
        note("tool", tool + " returned " + rows.size() + " record(s)");
        return rows;
    }

    void note(String step, String detail) {
        trace.add(Map.of("step", step, "detail", detail));
    }

    void addUsage(long input, long output) {
        inputTokens += input;
        outputTokens += output;
    }

    long inputTokens() {
        return inputTokens;
    }

    long outputTokens() {
        return outputTokens;
    }

    Break brk() {
        return brk;
    }

    Set<String> seenEvidence() {
        return seen;
    }

    List<Map<String, Object>> trace() {
        return trace;
    }

    private String inquire() {
        try {
            return bank.inquire(brk.reference()).name();
        } catch (BankGateway.BankUnavailableException e) {
            return "UNAVAILABLE: " + e.getMessage();
        }
    }

    private List<Map<String, Object>> query(String sql, Object... params) {
        for (Object param : params) {
            if (param == null) {
                return List.of(); // that side of the break has no record
            }
        }
        return db.sql(sql).params(params).query().listOfRows();
    }
}
