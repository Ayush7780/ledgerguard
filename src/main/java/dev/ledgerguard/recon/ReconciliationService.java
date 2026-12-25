package dev.ledgerguard.recon;

import dev.ledgerguard.common.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

/** Compares a bank statement with our payments. Matching is set-based SQL, so cost grows with the data, not round trips. */
@Service
public class ReconciliationService {
    public record Summary(UUID statementId, int lines, int breaks) {}

    private record Line(String reference, long amount, String narration) {}

    private static final RowMapper<Break> MAPPER = (rs, n) -> new Break(
            rs.getObject("id", UUID.class), rs.getObject("statement_id", UUID.class),
            Break.Type.valueOf(rs.getString("type")), rs.getString("reference"),
            rs.getObject("payment_id", UUID.class), rs.getObject("our_amount", Long.class),
            rs.getObject("bank_amount", Long.class), rs.getString("status"));

    private final JdbcClient db;
    private final JdbcTemplate batch;

    ReconciliationService(JdbcClient db, JdbcTemplate batch) {
        this.db = db;
        this.batch = batch;
    }

    @Transactional
    public Summary reconcile(String csv, Instant from, Instant to) {
        List<Line> lines = csv.lines().filter(l -> !l.isBlank()).map(ReconciliationService::parse).toList();
        UUID statement = UUID.randomUUID();
        db.sql("INSERT INTO statements (id, period_from, period_to) VALUES (?, ?, ?)")
                .params(statement, from.atOffset(ZoneOffset.UTC), to.atOffset(ZoneOffset.UTC)).update();
        batch.batchUpdate("INSERT INTO statement_lines (statement_id, reference, amount, narration) VALUES (?, ?, ?, ?)",
                lines, 1000, (ps, line) -> {
                    ps.setObject(1, statement);
                    ps.setString(2, line.reference());
                    ps.setLong(3, line.amount());
                    ps.setString(4, line.narration());
                });
        batch.execute("ANALYZE statement_lines"); // the planner has never seen these rows

        // Every reference the bank reported. Looks up payments of any age, so an old one is not called missing.
        int breaks = db.sql("""
                        INSERT INTO breaks (statement_id, type, reference, payment_id, our_amount, bank_amount)
                        SELECT :statement, type, reference, payment_id, our_amount, bank_amount FROM (
                            SELECT b.reference, p.id AS payment_id, p.amount AS our_amount, b.total AS bank_amount,
                                   CASE WHEN p.id IS NULL            THEN 'MISSING_IN_LEDGER'
                                        WHEN b.lines > 1             THEN 'DUPLICATE_AT_BANK'
                                        WHEN b.total <> p.amount     THEN 'AMOUNT_MISMATCH'
                                        WHEN p.status <> 'SETTLED'   THEN 'STATUS_MISMATCH' END AS type
                            FROM (SELECT reference, count(*) AS lines, sum(amount)::bigint AS total
                                  FROM statement_lines WHERE statement_id = :statement GROUP BY reference) b
                            LEFT JOIN payments p ON p.bank_reference = b.reference) compared
                        WHERE type IS NOT NULL
                        ON CONFLICT DO NOTHING""")
                .param("statement", statement).update();

        // Payments we sent in the period that the bank did not report.
        breaks += db.sql("""
                        INSERT INTO breaks (statement_id, type, reference, payment_id, our_amount)
                        SELECT :statement, 'MISSING_AT_BANK', p.bank_reference, p.id, p.amount FROM payments p
                        WHERE p.created_at >= :from AND p.created_at < :to
                          AND p.status IN ('SUBMITTED', 'UNKNOWN', 'SETTLED')
                          AND NOT EXISTS (SELECT 1 FROM statement_lines l
                                          WHERE l.statement_id = :statement AND l.reference = p.bank_reference)
                        ON CONFLICT DO NOTHING""")
                .param("statement", statement).param("from", from.atOffset(ZoneOffset.UTC))
                .param("to", to.atOffset(ZoneOffset.UTC)).update();
        return new Summary(statement, lines.size(), breaks);
    }

    public List<Break> list() {
        return db.sql("SELECT * FROM breaks ORDER BY created_at DESC, type LIMIT 200").query(MAPPER).list();
    }

    public Break get(UUID id) {
        return db.sql("SELECT * FROM breaks WHERE id = ?").param(id).query(MAPPER).optional()
                .orElseThrow(() -> ApiException.notFound("Break"));
    }

    /** Only an OPEN break can be closed, so two approvals cannot both act on it. */
    public void close(UUID id, String status) {
        if (db.sql("UPDATE breaks SET status = ? WHERE id = ? AND status = 'OPEN'").params(status, id).update() == 0) {
            throw ApiException.conflict("Break is no longer open");
        }
    }

    private static Line parse(String line) {
        String[] parts = line.split(",", 3);
        try {
            return new Line(parts[0].trim(), Long.parseLong(parts[1].trim()), parts.length > 2 ? parts[2].trim() : "");
        } catch (NumberFormatException | ArrayIndexOutOfBoundsException e) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Bad statement line: " + line);
        }
    }
}
