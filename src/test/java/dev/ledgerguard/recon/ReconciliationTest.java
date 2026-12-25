package dev.ledgerguard.recon;

import dev.ledgerguard.IntegrationTest;
import dev.ledgerguard.bank.SimulatedBank;
import dev.ledgerguard.payment.Payment;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.stream.Collectors;

import static dev.ledgerguard.payment.Payment.Status.*;
import static org.assertj.core.api.Assertions.assertThat;

class ReconciliationTest extends IntegrationTest {
    @Autowired ReconciliationService recon;
    @Autowired SimulatedBank bank;

    @Test
    void classifiesEveryKindOfBreakAndIgnoresMatches() {
        UUID merchant = merchant(100_000);
        Payment ok = pay(merchant, "acme", 1000);
        Payment declined = pay(merchant, "decline-x", 1000);
        Payment blackhole = pay(merchant, "blackhole-x", 1000);
        Payment lost = pay(merchant, "lost-x", 1000);
        Payment twice = pay(merchant, "double-x", 1000);
        Payment wrong = pay(merchant, "short-x", 1000);
        awaitStatus(ok.id(), SETTLED);
        awaitStatus(declined.id(), FAILED);
        awaitStatus(blackhole.id(), UNKNOWN);
        awaitStatus(lost.id(), UNKNOWN);
        awaitStatus(twice.id(), SETTLED);
        awaitStatus(wrong.id(), SETTLED);
        String stranger = "STRANGER-" + UUID.randomUUID();
        bank.record(stranger, 500, "CHQ");

        Instant to = Instant.now().plusSeconds(1);
        Instant from = to.minus(Duration.ofHours(1));
        recon.reconcile(bank.statement(from, to), from, to);

        assertThat(typeOf(ok)).isNull();
        assertThat(typeOf(declined)).isNull();
        assertThat(typeOf(blackhole)).isEqualTo("STATUS_MISMATCH");
        assertThat(typeOf(lost)).isEqualTo("MISSING_AT_BANK");
        assertThat(typeOf(twice)).isEqualTo("DUPLICATE_AT_BANK");
        assertThat(typeOf(wrong)).isEqualTo("AMOUNT_MISMATCH");
        assertThat(typeOf(stranger)).isEqualTo("MISSING_IN_LEDGER");

        // Same statement again: nothing new, because those breaks are still unresolved.
        assertThat(recon.reconcile(bank.statement(from, to), from, to).breaks()).isZero();
    }

    @Test
    void reconcilesOneHundredThousandLines() {
        // Bare payment rows in their own period; the ledger is not what this measures.
        UUID merchant = merchant(0);
        String run = UUID.randomUUID().toString().substring(0, 8);
        db.sql("""
                INSERT INTO payments (id, merchant_account_id, idempotency_key, request_hash, bank_reference,
                                      beneficiary, amount, status, created_at)
                SELECT gen_random_uuid(), :merchant, 'bulk-' || i, '', :run || '-' || i, 'bulk', 1000 + i, 'SETTLED',
                       timestamptz '2020-01-01 12:00Z' FROM generate_series(1, 100000) i""")
                .param("merchant", merchant).param("run", run).update();
        // Leave out every 10,000th payment and change the amount of every 10,000th plus one.
        String csv = java.util.stream.IntStream.rangeClosed(1, 100_000).filter(i -> i % 10_000 != 0)
                .mapToObj(i -> run + "-" + i + "," + (i % 10_000 == 1 ? 1 : 1000 + i) + ",bulk")
                .collect(Collectors.joining("\n"));

        long start = System.nanoTime();
        var summary = recon.reconcile(csv, Instant.parse("2020-01-01T00:00:00Z"), Instant.parse("2020-01-02T00:00:00Z"));
        System.out.printf("BENCHMARK reconciled %d lines in %d ms%n", summary.lines(), (System.nanoTime() - start) / 1_000_000);

        assertThat(summary.breaks()).isEqualTo(20);
    }

    private String typeOf(Payment payment) {
        return typeOf(payment.bankReference());
    }

    private String typeOf(String reference) {
        return db.sql("SELECT type FROM breaks WHERE reference = ?").param(reference).query(String.class).optional().orElse(null);
    }
}
