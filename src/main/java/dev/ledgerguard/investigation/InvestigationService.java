package dev.ledgerguard.investigation;

import com.anthropic.errors.AnthropicException;
import dev.ledgerguard.bank.BankGateway;
import dev.ledgerguard.common.ApiException;
import dev.ledgerguard.common.Telemetry;
import dev.ledgerguard.knowledge.KnowledgeBase;
import dev.ledgerguard.payment.PaymentService;
import dev.ledgerguard.recon.Break;
import dev.ledgerguard.recon.ReconciliationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Investigators propose, people approve, and this class carries out approved actions after checking them again. */
@Service
public class InvestigationService {
    private static final Logger log = LoggerFactory.getLogger(InvestigationService.class);

    public record Investigation(UUID id, UUID breakId, String engine, Finding finding,
                                List<Map<String, Object>> trace, String status, String requestedBy, String decidedBy) {}

    private final JdbcClient db;
    private final BankGateway bank;
    private final ReconciliationService recon;
    private final PaymentService payments;
    private final Investigator investigator;
    private final RuleInvestigator rules;
    private final JsonMapper json;
    private final KnowledgeBase knowledge;
    private final Telemetry telemetry;

    InvestigationService(JdbcClient db, BankGateway bank, ReconciliationService recon, PaymentService payments,
                         Investigator investigator, RuleInvestigator rules, JsonMapper json,
                         KnowledgeBase knowledge, Telemetry telemetry) {
        this.knowledge = knowledge;
        this.telemetry = telemetry;
        this.db = db;
        this.bank = bank;
        this.recon = recon;
        this.payments = payments;
        this.investigator = investigator;
        this.rules = rules;
        this.json = json;
    }

    /** Not transactional: a model call can take many seconds and must not hold a database connection. */
    public Investigation investigate(UUID breakId, String requestedBy) {
        Break brk = recon.get(breakId);
        if (!brk.status().equals("OPEN")) {
            throw ApiException.conflict("Break is no longer open");
        }
        CaseFile file = new CaseFile(brk, db, bank, knowledge);
        String engine = investigator.name();
        Finding finding;
        long started = System.nanoTime();
        try {
            finding = investigator.investigate(file);
        } catch (AnthropicException e) {
            log.warn("Model unavailable, using rules for break {}", breakId, e);
            file.note("fallback", "Model unavailable, rules used instead");
            engine = rules.name() + " (model unavailable)";
            finding = rules.investigate(file);
        }
        telemetry.investigation(engine, finding.action().name(), System.nanoTime() - started,
                file.inputTokens(), file.outputTokens(),
                file.trace().stream().filter(step -> "guardrail".equals(step.get("step"))).count());
        UUID id = UUID.randomUUID();
        try {
            db.sql("""
                            INSERT INTO investigations (id, break_id, engine, root_cause, action, confidence, summary, evidence, trace, requested_by)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?)""")
                    .params(id, breakId, engine, finding.rootCause().name(), finding.action().name(),
                            finding.confidence().name(), finding.summary(),
                            json.writeValueAsString(finding.evidence()), json.writeValueAsString(file.trace()), requestedBy).update();
        } catch (DuplicateKeyException e) {
            throw ApiException.conflict("This break already has a finding waiting for a decision");
        }
        return get(id);
    }

    @Transactional
    public Investigation approve(UUID id, String decidedBy, String note) {
        decide(id, "APPROVED", decidedBy);
        Investigation approved = get(id);
        Break brk = recon.get(approved.breakId());
        switch (approved.finding().action()) {
            case MARK_SETTLED -> {
                require(brk.type() == Break.Type.STATUS_MISMATCH && brk.ourAmount().equals(brk.bankAmount()),
                        "The bank's amount does not match");
                require(payments.settle(brk.paymentId(), "Approved by " + decidedBy), "Payment already has an outcome");
                recon.close(brk.id(), "RESOLVED");
            }
            case RELEASE_FUNDS -> {
                // The world may have changed since the investigation, so ask the bank again.
                require(brk.type() == Break.Type.MISSING_AT_BANK && bankHasNoRecord(brk), "The bank may have paid this");
                require(new CaseFile(brk, db, bank, knowledge).call("find_unmatched_lines").isEmpty(),
                        "The statement has an unexplained payment of the same amount");
                require(payments.fail(brk.paymentId(), "Approved by " + decidedBy), "Payment already has an outcome");
                recon.close(brk.id(), "RESOLVED");
            }
            case RAISE_BANK_DISPUTE -> recon.close(brk.id(), "DISPUTED");
            case ESCALATE -> recon.close(brk.id(), "ESCALATED");
        }
        knowledge.rememberCase("case-" + id, brk.type().name(), approved.finding().rootCause().name(),
                approved.finding().action().name(), note);
        return get(id);
    }

    @Transactional
    public Investigation reject(UUID id, String decidedBy) {
        decide(id, "REJECTED", decidedBy);
        return get(id);
    }

    public Investigation get(UUID id) {
        return query("WHERE id = ?", id).stream().findFirst().orElseThrow(() -> ApiException.notFound("Investigation"));
    }

    public List<Investigation> forBreak(UUID breakId) {
        return query("WHERE break_id = ? ORDER BY created_at DESC", breakId);
    }

    private void decide(UUID id, String status, String decidedBy) {
        require(!get(id).requestedBy().equals(decidedBy), "Someone else must decide: you requested this investigation");
        int changed = db.sql("""
                        UPDATE investigations SET status = ?, decided_by = ?, decided_at = now()
                        WHERE id = ? AND status = 'PROPOSED'""").params(status, decidedBy, id).update();
        require(changed == 1, "This finding was already decided");
    }

    private boolean bankHasNoRecord(Break brk) {
        try {
            return bank.inquire(brk.reference()) == BankGateway.Inquiry.NOT_FOUND;
        } catch (BankGateway.BankUnavailableException e) {
            return false;
        }
    }

    private static void require(boolean condition, String otherwise) {
        if (!condition) {
            throw ApiException.conflict(otherwise);
        }
    }

    @SuppressWarnings("unchecked")
    private List<Investigation> query(String where, UUID param) {
        return db.sql("SELECT * FROM investigations " + where).param(param).query((rs, n) -> new Investigation(
                rs.getObject("id", UUID.class), rs.getObject("break_id", UUID.class), rs.getString("engine"),
                new Finding(Finding.RootCause.valueOf(rs.getString("root_cause")),
                        Finding.Action.valueOf(rs.getString("action")),
                        Finding.Confidence.valueOf(rs.getString("confidence")), rs.getString("summary"),
                        json.readValue(rs.getString("evidence"), List.class)),
                json.readValue(rs.getString("trace"), List.class),
                rs.getString("status"), rs.getString("requested_by"), rs.getString("decided_by"))).list();
    }
}
