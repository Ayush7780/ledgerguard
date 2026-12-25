package dev.ledgerguard.demo;

import dev.ledgerguard.bank.SimulatedBank;
import dev.ledgerguard.common.ApiException;
import dev.ledgerguard.ledger.Ledger;
import dev.ledgerguard.payment.PaymentService;
import dev.ledgerguard.recon.ReconciliationService;
import dev.ledgerguard.security.Users;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.*;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Drives the browser demo. Exists only with the "demo" profile. */
@RestController
@Profile("demo")
@RequestMapping("/api/demo")
class DemoController {
    private static final List<String> BENEFICIARIES = List.of("acme-supplies", "ravi-traders", "sunrise-foods",
            "green-farms", "decline-closed-account", "timeout-metro-steel", "blackhole-city-power",
            "lost-kiran-stores", "double-omega-print", "short-delta-tools", "inject-shady-vendor");

    private final Ledger ledger;
    private final PaymentService payments;
    private final SimulatedBank bank;
    private final ReconciliationService recon;
    private final JdbcClient db;
    private final Users users;

    DemoController(Ledger ledger, PaymentService payments, SimulatedBank bank, ReconciliationService recon, JdbcClient db,
                   Users users) {
        this.users = users;
        this.ledger = ledger;
        this.payments = payments;
        this.bank = bank;
        this.recon = recon;
        this.db = db;
    }

    /** Signs a visitor in without a password. Merchants get a fresh, funded account. */
    @PostMapping("/token/{role}")
    Map<String, Object> token(@PathVariable Users.Role role) {
        if (role == Users.Role.ADMIN) {
            throw ApiException.notFound("Demo role");
        }
        UUID merchant = role == Users.Role.MERCHANT
                ? ledger.openMerchantAccount("DEMO-" + UUID.randomUUID(), 10_00_00_000_00L) : null;
        String token = users.token("demo-" + role.name().toLowerCase(), role, merchant);
        return merchant == null ? Map.of("token", token) : Map.of("token", token, "merchant", merchant);
    }

    @PostMapping("/payments")
    Map<String, Object> sendPayments() {
        UUID merchant = ledger.openMerchantAccount("DEMO-" + UUID.randomUUID(), 10_00_000_00L);
        long amount = 1_000_00;
        for (String beneficiary : BENEFICIARIES) {
            payments.create(merchant, UUID.randomUUID().toString(), beneficiary, amount);
            amount += 250_00;
        }
        bank.record("UNKNOWN-" + UUID.randomUUID().toString().substring(0, 8), 777_00, "CHQ CLEARING 004512");
        return Map.of("merchant", merchant, "payments", BENEFICIARIES.size());
    }

    @PostMapping("/reconcile")
    ReconciliationService.Summary reconcile() {
        Instant to = Instant.now().plusSeconds(1);
        Instant from = to.minus(Duration.ofDays(1));
        return recon.reconcile(bank.statement(from, to), from, to);
    }

    @GetMapping("/status")
    Map<String, Object> status() {
        return Map.of(
                "payments", db.sql("SELECT status, count(*) AS count FROM payments GROUP BY status ORDER BY status").query().listOfRows(),
                "ledgerTotal", db.sql("SELECT coalesce(sum(amount), 0) FROM postings").query(Long.class).single());
    }
}
