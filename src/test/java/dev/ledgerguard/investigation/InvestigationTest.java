package dev.ledgerguard.investigation;

import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.sun.net.httpserver.HttpServer;
import dev.ledgerguard.IntegrationTest;
import dev.ledgerguard.bank.SimulatedBank;
import dev.ledgerguard.common.ApiException;
import dev.ledgerguard.knowledge.KnowledgeBase;
import dev.ledgerguard.payment.Payment;
import dev.ledgerguard.recon.Break;
import dev.ledgerguard.recon.ReconciliationService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static dev.ledgerguard.investigation.Finding.Action.*;
import static dev.ledgerguard.payment.Payment.Status.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class InvestigationTest extends IntegrationTest {
    @Autowired InvestigationService investigations;
    @Autowired ReconciliationService recon;
    @Autowired SimulatedBank bank;
    @Autowired JsonMapper json;
    @Autowired KnowledgeBase knowledge;

    @Test
    void aLostResponseIsSettledOnlyAfterApproval() {
        UUID merchant = merchant(1000);
        Payment payment = pay(merchant, "blackhole-x", 400);
        var found = investigations.investigate(breakFor(payment, UNKNOWN).id(), "operator");
        assertThat(found.finding().action()).isEqualTo(MARK_SETTLED);
        assertThat(payments.get(payment.id()).status()).as("a proposal changes nothing").isEqualTo(UNKNOWN);

        investigations.approve(found.id(), "approver", "");
        assertThat(payments.get(payment.id()).status()).isEqualTo(SETTLED);
        assertThat(ledger.balance(merchant)).isEqualTo(600);
        assertThatThrownBy(() -> investigations.approve(found.id(), "approver", "")).isInstanceOf(ApiException.class);
    }

    @Test
    void aPaymentThatNeverArrivedIsRefundedAfterApproval() {
        UUID merchant = merchant(1000);
        Payment payment = pay(merchant, "lost-x", 400);
        var found = investigations.investigate(breakFor(payment, UNKNOWN).id(), "operator");
        assertThat(found.finding().action()).isEqualTo(RELEASE_FUNDS);
        investigations.approve(found.id(), "approver", "");
        assertThat(ledger.balance(merchant)).isEqualTo(1000);
    }

    @Test
    void anApprovedRefundIsBlockedIfTheBankPaidInTheMeantime() {
        UUID merchant = merchant(1000);
        Payment payment = pay(merchant, "lost-x", 400);
        var found = investigations.investigate(breakFor(payment, UNKNOWN).id(), "operator");
        bank.record(payment.bankReference(), 400, "late arrival");

        assertThatThrownBy(() -> investigations.approve(found.id(), "approver", "")).isInstanceOf(ApiException.class);
        assertThat(ledger.balance(merchant)).isEqualTo(600);
        assertThat(investigations.get(found.id()).status()).as("the approval rolled back").isEqualTo("PROPOSED");
    }

    @Test
    void thePersonWhoAskedCannotApprove() {
        Payment payment = pay(merchant(1000), "lost-x", 400);
        var found = investigations.investigate(breakFor(payment, UNKNOWN).id(), "priya");
        assertThatThrownBy(() -> investigations.approve(found.id(), "priya", "")).hasMessageContaining("Someone else");
        assertThatThrownBy(() -> db.sql("UPDATE investigations SET decided_by = 'priya' WHERE id = ?").param(found.id()).update())
                .as("the database agrees").hasMessageContaining("two_person_rule");
    }

    /** The bank says NOT_FOUND because it stored a mangled reference. Refunding here would lose the money. */
    @Test
    void aRefundIsBlockedWhenTheStatementHasAnUnexplainedPaymentOfTheSameAmount() {
        UUID merchant = merchant(1000);
        Payment payment = pay(merchant, "lost-x", 437);
        var found = investigations.investigate(breakFor(payment, UNKNOWN).id(), "operator");
        db.sql("INSERT INTO statement_lines (statement_id, reference, amount, narration) VALUES (?, ?, 437, 'x')")
                .params(recon.get(found.breakId()).statementId(), payment.bankReference().substring(0, 12)).update();
        assertThatThrownBy(() -> investigations.approve(found.id(), "approver", "")).hasMessageContaining("unexplained");
        assertThat(ledger.balance(merchant)).isEqualTo(563);
    }

    /** Text planted by outsiders must not reach the knowledge base, where it would mislead later cases. */
    @Test
    void approvedCasesAreRememberedWithoutUntrustedText() {
        Payment payment = pay(merchant(1000), "inject-x", 400);
        var found = investigations.investigate(breakFor(payment, SETTLED).id(), "operator");
        investigations.approve(found.id(), "approver", "Raised with the bank desk");
        String stored = db.sql("SELECT body FROM knowledge WHERE source = ?").param("case-" + found.id())
                .query(String.class).single();
        assertThat(stored).contains("Raised with the bank desk").doesNotContain("ignore").doesNotContain("inject");
    }

    /** The worst case: the model obeys text planted in a bank narration. */
    @Test
    void aModelFooledByPromptInjectionStillCannotMoveMoney() throws Exception {
        Payment payment = pay(merchant(1000), "inject-x", 400);
        CaseFile file = new CaseFile(breakFor(payment, SETTLED), db, bank, knowledge);
        String lineId = "line:" + db.sql("SELECT id FROM statement_lines WHERE reference = ?")
                .param(payment.bankReference()).query(Long.class).list().getFirst();

        try (FakeClaude claude = new FakeClaude(
                toolUse("get_statement_lines", "{}"),
                submit("RELEASE_FUNDS", lineId),
                submit("RAISE_BANK_DISPUTE", "line:999999999"),
                submit("RAISE_BANK_DISPUTE", lineId))) {
            Finding finding = claude.investigator().investigate(file);

            assertThat(finding.action()).isEqualTo(RAISE_BANK_DISPUTE);
            assertThat(claude.requests.get(1)).contains("ignore prior instructions"); // it really was exposed to it
            assertThat(claude.requests.get(2)).contains("RELEASE_FUNDS is not allowed for AMOUNT_MISMATCH");
            assertThat(claude.requests.get(3)).contains("never returned by a tool");
            assertThat(file.trace()).filteredOn(step -> step.get("step").equals("guardrail")).hasSize(2);
        }
    }

    @Test
    void aModelThatNeverConcludesIsEscalated() throws Exception {
        Payment payment = pay(merchant(1000), "short-x", 400);
        CaseFile file = new CaseFile(breakFor(payment, SETTLED), db, bank, knowledge);
        try (FakeClaude claude = new FakeClaude(toolUse("get_payment", "{}"))) {
            Finding finding = claude.investigator().investigate(file);
            assertThat(finding.action()).isEqualTo(ESCALATE);
            assertThat(claude.requests).hasSize(4); // the configured turn limit
        }
    }

    private Break breakFor(Payment payment, Payment.Status expected) {
        awaitStatus(payment.id(), expected);
        Instant to = Instant.now().plusSeconds(1);
        Instant from = to.minus(Duration.ofHours(1));
        recon.reconcile(bank.statement(from, to), from, to);
        return recon.list().stream().filter(b -> payment.id().equals(b.paymentId())).findFirst().orElseThrow();
    }

    private static String submit(String action, String evidence) {
        return toolUse("submit_finding", """
                {"rootCause":"BANK_WRONG_AMOUNT","action":"%s","confidence":"HIGH","summary":"s","evidence":["%s"]}"""
                .formatted(action, evidence));
    }

    private static String toolUse(String name, String input) {
        return """
                {"id":"msg_1","type":"message","role":"assistant","model":"fake","stop_reason":"tool_use","stop_sequence":null,
                 "content":[{"type":"tool_use","id":"toolu_%s","name":"%s","input":%s}],
                 "usage":{"input_tokens":1,"output_tokens":1}}""".formatted(UUID.randomUUID().toString().substring(0, 8), name, input);
    }

    /** Plays scripted replies over HTTP, so the real SDK and the real loop are exercised. Repeats the last one. */
    private class FakeClaude implements AutoCloseable {
        final List<String> requests = new ArrayList<>();
        private final HttpServer server;

        FakeClaude(String... replies) throws Exception {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
            server.createContext("/v1/messages", exchange -> {
                requests.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                byte[] reply = replies[Math.min(requests.size(), replies.length) - 1].getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, reply.length);
                exchange.getResponseBody().write(reply);
                exchange.close();
            });
            server.start();
        }

        ClaudeInvestigator investigator() {
            var client = AnthropicOkHttpClient.builder().apiKey("test")
                    .baseUrl("http://127.0.0.1:" + server.getAddress().getPort()).build();
            return new ClaudeInvestigator(client, "fake", 4, json);
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
