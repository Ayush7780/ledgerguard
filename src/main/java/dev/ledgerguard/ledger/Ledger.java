package dev.ledgerguard.ledger;

import dev.ledgerguard.common.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/**
 * Double-entry ledger. Every movement is one journal entry whose postings sum to zero.
 * The database enforces balance, immutability and "once per payment"; this class only writes entries.
 */
@Service
public class Ledger {
    private static final UUID BANK = UUID.fromString("00000000-0000-0000-0000-000000000001");
    private static final UUID CLEARING = UUID.fromString("00000000-0000-0000-0000-000000000002");

    private final JdbcClient db;

    Ledger(JdbcClient db) {
        this.db = db;
    }

    @Transactional
    public UUID openMerchantAccount(String code, long openingBalance) {
        UUID id = UUID.randomUUID();
        db.sql("INSERT INTO accounts (id, code, type) VALUES (?, ?, 'MERCHANT')").params(id, code).update();
        if (openingBalance > 0) {
            credit(id, openingBalance);
            transfer(null, "FUNDING", BANK, id, openingBalance);
        }
        return id;
    }

    /** Reserves money before the bank is contacted. Throws if the merchant cannot cover it. */
    @Transactional(propagation = Propagation.MANDATORY)
    public void hold(UUID paymentId, UUID merchant, long amount) {
        // Check and debit in one statement: concurrent payouts cannot both pass the check.
        int debited = db.sql("UPDATE accounts SET balance = balance - :amount WHERE id = :id AND balance >= :amount")
                .param("amount", amount).param("id", merchant).update();
        if (debited == 0) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "Insufficient funds");
        }
        transfer(paymentId, "HOLD", merchant, CLEARING, amount);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void settle(UUID paymentId, long amount) {
        transfer(paymentId, "SETTLE", CLEARING, BANK, amount);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void release(UUID paymentId, UUID merchant, long amount) {
        credit(merchant, amount);
        transfer(paymentId, "RELEASE", CLEARING, merchant, amount);
    }

    public long balance(UUID merchant) {
        return db.sql("SELECT balance FROM accounts WHERE id = ?").param(merchant).query(Long.class).optional()
                .orElseThrow(() -> ApiException.notFound("Account"));
    }

    private void credit(UUID merchant, long amount) {
        db.sql("UPDATE accounts SET balance = balance + ? WHERE id = ?").params(amount, merchant).update();
    }

    private void transfer(UUID paymentId, String kind, UUID from, UUID to, long amount) {
        UUID entry = UUID.randomUUID();
        db.sql("INSERT INTO journal_entries (id, payment_id, kind) VALUES (:id, :payment, :kind)")
                .param("id", entry).param("payment", paymentId, java.sql.Types.OTHER).param("kind", kind).update();
        db.sql("INSERT INTO postings (entry_id, account_id, amount) VALUES (?, ?, ?), (?, ?, ?)")
                .params(entry, from, -amount, entry, to, amount).update();
    }
}
