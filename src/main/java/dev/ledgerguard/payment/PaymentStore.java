package dev.ledgerguard.payment;

import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Repository
class PaymentStore {
    private static final RowMapper<Payment> MAPPER = (rs, n) -> new Payment(
            rs.getObject("id", UUID.class), rs.getObject("merchant_account_id", UUID.class),
            rs.getString("bank_reference"), rs.getString("beneficiary"), rs.getLong("amount"),
            Payment.Status.valueOf(rs.getString("status")), rs.getTimestamp("created_at").toInstant());

    private final JdbcClient db;

    PaymentStore(JdbcClient db) {
        this.db = db;
    }

    /** False if this merchant already used the key. A concurrent duplicate waits here for the first to commit. */
    boolean insert(UUID id, UUID merchant, String key, String hash, String beneficiary, long amount) {
        return db.sql("""
                        INSERT INTO payments (id, merchant_account_id, idempotency_key, request_hash,
                                              bank_reference, beneficiary, amount, status)
                        VALUES (?, ?, ?, ?, ?, ?, ?, 'PENDING')
                        ON CONFLICT (merchant_account_id, idempotency_key) DO NOTHING""")
                .params(id, merchant, key, hash, "LG" + id.toString().replace("-", ""), beneficiary, amount)
                .update() == 1;
    }

    Optional<Payment> find(UUID id) {
        return db.sql("SELECT * FROM payments WHERE id = ?").param(id).query(MAPPER).optional();
    }

    Optional<Payment> findByReference(String reference) {
        return db.sql("SELECT * FROM payments WHERE bank_reference = ?").param(reference).query(MAPPER).optional();
    }

    /** Matches the key only when the original request had the same content. */
    Optional<Payment> findByKey(UUID merchant, String key, String hash) {
        return db.sql("SELECT * FROM payments WHERE merchant_account_id = ? AND idempotency_key = ? AND request_hash = ?")
                .params(merchant, key, hash).query(MAPPER).optional();
    }

    /** Compare-and-set. Exactly one caller wins each transition, so only one may post to the ledger. */
    boolean transition(UUID id, Payment.Status to, int checkAfterSeconds, Payment.Status... from) {
        return db.sql("""
                        UPDATE payments SET status = :to, updated_at = now(),
                               next_check_at = now() + make_interval(secs => :delay)
                        WHERE id = :id AND status IN (:from)""")
                .param("to", to.name()).param("delay", checkAfterSeconds).param("id", id)
                .param("from", Arrays.stream(from).map(Enum::name).toList())
                .update() == 1;
    }

    /** Claims payments with no known outcome and backs off exponentially, up to five minutes. */
    List<Payment> claimForStatusCheck(int limit) {
        return db.sql("""
                        UPDATE payments SET status_checks = status_checks + 1,
                               next_check_at = now() + make_interval(secs => least(300, power(2, least(status_checks, 10))))
                        WHERE id IN (SELECT id FROM payments
                                     WHERE status IN ('SUBMITTED', 'UNKNOWN') AND next_check_at <= now()
                                     ORDER BY next_check_at LIMIT ? FOR UPDATE SKIP LOCKED)
                        RETURNING *""")
                .param(limit).query(MAPPER).list();
    }

    void event(UUID paymentId, String type, String detail) {
        db.sql("INSERT INTO payment_events (payment_id, type, detail) VALUES (?, ?, ?)")
                .params(paymentId, type, detail).update();
    }

    void enqueue(String topic, String key, String payload, String traceParent) {
        db.sql("INSERT INTO outbox (topic, message_key, payload, trace_parent) VALUES (:topic, :key, :payload, :trace)")
                .param("topic", topic).param("key", key).param("payload", payload)
                .param("trace", traceParent, java.sql.Types.VARCHAR).update();
    }

    boolean firstCallback(String eventId) {
        return db.sql("INSERT INTO bank_callbacks (event_id) VALUES (?) ON CONFLICT DO NOTHING")
                .param(eventId).update() == 1;
    }
}
