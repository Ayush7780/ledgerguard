package dev.ledgerguard.payment;

import dev.ledgerguard.common.ApiException;
import dev.ledgerguard.common.Telemetry;
import dev.ledgerguard.ledger.Ledger;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;

import static dev.ledgerguard.payment.Payment.Status.*;

/** Owns every payment state change. A state change and its ledger entry always share one transaction. */
@Service
public class PaymentService {
    static final String SUBMIT_TOPIC = "payments.submit";

    private final PaymentStore store;
    private final Ledger ledger;
    private final Telemetry telemetry;

    PaymentService(PaymentStore store, Ledger ledger, Telemetry telemetry) {
        this.telemetry = telemetry;
        this.store = store;
        this.ledger = ledger;
    }

    /** Saves the payment, holds the money and queues the bank call, all or nothing. */
    @Transactional
    public Payment create(UUID merchant, String idempotencyKey, String beneficiary, long amount) {
        ledger.balance(merchant); // 404 for an unknown account
        UUID id = UUID.randomUUID();
        String hash = sha256(beneficiary + '\n' + amount);
        if (!store.insert(id, merchant, idempotencyKey, hash, beneficiary, amount)) {
            return store.findByKey(merchant, idempotencyKey, hash).orElseThrow(() -> new ApiException(
                    HttpStatus.UNPROCESSABLE_CONTENT, "Idempotency-Key was already used for a different request"));
        }
        ledger.hold(id, merchant, amount);
        store.event(id, "CREATED", "Funds held");
        store.enqueue(SUBMIT_TOPIC, id.toString(), id.toString(), telemetry.traceParent());
        return get(id);
    }

    public Payment get(UUID id) {
        return store.find(id).orElseThrow(() -> ApiException.notFound("Payment"));
    }

    /** Claims the right to call the bank. A redelivered message gets false, so the bank is called at most once. */
    @Transactional
    public boolean claimForSubmission(UUID id) {
        // If we crash after this commit, the status poller finds the payment 30 seconds later.
        boolean claimed = store.transition(id, SUBMITTED, 30, PENDING);
        if (claimed) {
            store.event(id, "SUBMITTED", "Sending to bank");
        }
        return claimed;
    }

    @Transactional
    public void markUnknown(UUID id, String reason) {
        if (store.transition(id, UNKNOWN, 1, SUBMITTED)) {
            store.event(id, "UNKNOWN", reason);
            telemetry.paymentOutcome("unknown");
        }
    }

    @Transactional
    public boolean settle(UUID id, String source) {
        Payment payment = get(id);
        if (!store.transition(id, SETTLED, 0, SUBMITTED, UNKNOWN)) {
            return false;
        }
        ledger.settle(id, payment.amount());
        store.event(id, "SETTLED", source);
        telemetry.paymentOutcome("settled");
        return true;
    }

    @Transactional
    public boolean fail(UUID id, String source) {
        Payment payment = get(id);
        if (!store.transition(id, FAILED, 0, SUBMITTED, UNKNOWN)) {
            return false;
        }
        ledger.release(id, payment.merchantAccountId(), payment.amount());
        store.event(id, "FAILED", source);
        telemetry.paymentOutcome("failed");
        return true;
    }

    /** Applies a bank callback. Deduplication commits with the state change, so a crash cannot lose either. */
    @Transactional
    public void applyCallback(String eventId, String reference, boolean settled) {
        Payment payment = store.findByReference(reference).orElseThrow(() -> ApiException.notFound("Payment"));
        if (!store.firstCallback(eventId)) {
            return;
        }
        boolean applied = settled ? settle(payment.id(), "Bank callback") : fail(payment.id(), "Bank callback");
        if (!applied) {
            store.event(payment.id(), "CALLBACK_IGNORED",
                    "Bank said " + (settled ? "SETTLED" : "FAILED") + " while payment was " + get(payment.id()).status());
        }
    }

    private static String sha256(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
