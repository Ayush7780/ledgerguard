package dev.ledgerguard.payment;

import dev.ledgerguard.IntegrationTest;
import dev.ledgerguard.common.ApiException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.kafka.core.KafkaTemplate;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.IntStream;

import static dev.ledgerguard.payment.Payment.Status.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class PaymentTest extends IntegrationTest {
    @Autowired KafkaTemplate<String, String> kafka;

    @Test
    void settlesANormalPayment() {
        UUID merchant = merchant(1000);
        Payment payment = pay(merchant, "acme", 400);
        awaitStatus(payment.id(), SETTLED);
        assertThat(ledger.balance(merchant)).isEqualTo(600);
    }

    @Test
    void returnsTheMoneyWhenTheBankDeclines() {
        UUID merchant = merchant(1000);
        Payment payment = pay(merchant, "decline-x", 400);
        awaitStatus(payment.id(), FAILED);
        assertThat(ledger.balance(merchant)).isEqualTo(1000);
    }

    @Test
    void aTimeoutIsResolvedByAskingTheBankNotByPayingAgain() {
        Payment payment = pay(merchant(1000), "timeout-x", 400);
        awaitStatus(payment.id(), SETTLED);
        assertThat(eventTypes(payment.id())).containsExactly("CREATED", "SUBMITTED", "UNKNOWN", "SETTLED");
        assertThat(timesPaid(payment)).isEqualTo(1);
    }

    @Test
    void concurrentRetriesWithOneKeyCreateOnePayment() throws Exception {
        UUID merchant = merchant(10_000);
        List<Payment> results = inParallel(50, i -> payments.create(merchant, "same-key", "acme", 100));
        assertThat(results).extracting(Payment::id).containsOnly(results.getFirst().id());
        assertThat(ledger.balance(merchant)).isEqualTo(9_900);
    }

    @Test
    void aKeyCannotBeReusedForADifferentRequest() {
        UUID merchant = merchant(1000);
        payments.create(merchant, "k", "acme", 100);
        assertThatThrownBy(() -> payments.create(merchant, "k", "acme", 200))
                .isInstanceOf(ApiException.class).hasMessageContaining("422");
        assertThat(ledger.balance(merchant)).isEqualTo(900);
    }

    @Test
    void concurrentPayoutsCannotOverdraw() throws Exception {
        UUID merchant = merchant(1_000);
        List<Boolean> accepted = inParallel(200, i -> {
            try {
                pay(merchant, "acme", 100);
                return true;
            } catch (ApiException e) {
                return false;
            }
        });
        assertThat(accepted).filteredOn(ok -> ok).hasSize(10);
        assertThat(ledger.balance(merchant)).isZero();
    }

    @Test
    void aRedeliveredMessageDoesNotPayTwice() throws Exception {
        Payment payment = pay(merchant(1000), "acme", 400);
        for (int i = 0; i < 5; i++) {
            kafka.send(PaymentService.SUBMIT_TOPIC, payment.id().toString(), payment.id().toString()).get();
        }
        awaitStatus(payment.id(), SETTLED);
        // A later message on the same key is processed after the duplicates, so they are done once it settles.
        Payment marker = pay(merchant(1000), "acme", 1);
        kafka.send(PaymentService.SUBMIT_TOPIC, payment.id().toString(), marker.id().toString()).get();
        awaitStatus(marker.id(), SETTLED);
        assertThat(timesPaid(payment)).isEqualTo(1);
    }

    @Test
    void callbacksAreVerifiedAndAppliedOnce() throws Exception {
        UUID merchant = merchant(1000);
        Payment payment = pay(merchant, "lost-x", 400);
        awaitStatus(payment.id(), UNKNOWN);
        String body = "{\"eventId\":\"%s\",\"reference\":\"%s\",\"status\":\"FAILED\"}"
                .formatted(UUID.randomUUID(), payment.bankReference());

        http.perform(callback(body, "0000")).andExpect(status().isUnauthorized());
        assertThat(payments.get(payment.id()).status()).isEqualTo(UNKNOWN);

        for (int i = 0; i < 3; i++) {
            http.perform(callback(body, sign(body))).andExpect(status().isNoContent());
        }
        assertThat(ledger.balance(merchant)).isEqualTo(1000);
        assertThat(eventTypes(payment.id())).containsOnlyOnce("FAILED").doesNotContain("CALLBACK_IGNORED");
    }

    @Test
    void aContradictoryCallbackIsRecordedButMovesNothing() {
        UUID merchant = merchant(1000);
        Payment payment = pay(merchant, "acme", 400);
        awaitStatus(payment.id(), SETTLED);
        payments.applyCallback(UUID.randomUUID().toString(), payment.bankReference(), false);
        assertThat(eventTypes(payment.id())).endsWith("CALLBACK_IGNORED");
        assertThat(ledger.balance(merchant)).isEqualTo(600);
    }

    @Test
    void theDatabaseItselfRejectsBadAccounting() {
        UUID merchant = merchant(1000);
        assertThatThrownBy(() -> db.sql("UPDATE postings SET amount = 5 WHERE account_id = ?").param(merchant).update())
                .hasMessageContaining("append-only");
        assertThatThrownBy(() -> db.sql("""
                INSERT INTO postings (entry_id, account_id, amount)
                SELECT entry_id, account_id, 5 FROM postings WHERE account_id = ?""").param(merchant).update())
                .hasMessageContaining("does not balance");
    }

    @Test
    void invalidRequestsAreRejected() throws Exception {
        UUID merchant = merchant(10);
        http.perform(post("/api/payments").with(as("MERCHANT", merchant)).header("Idempotency-Key", "x").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"merchantAccountId\":\"%s\",\"beneficiary\":\"a\",\"amount\":-5}".formatted(merchant)))
                .andExpect(status().isBadRequest());
    }

    private List<String> eventTypes(UUID payment) {
        return db.sql("SELECT type FROM payment_events WHERE payment_id = ? ORDER BY id").param(payment)
                .query(String.class).list();
    }

    private long timesPaid(Payment payment) {
        return db.sql("SELECT count(*) FROM simulated_bank_records WHERE reference = ?").param(payment.bankReference())
                .query(Long.class).single();
    }

    private static org.springframework.test.web.servlet.RequestBuilder callback(String body, String signature) {
        return post("/api/bank/callbacks").header("X-Signature", signature)
                .contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private static String sign(String body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(CALLBACK_SECRET.getBytes(), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(body.getBytes()));
    }

    private interface Task<T> {
        T run(int i) throws Exception;
    }

    private static <T> List<T> inParallel(int n, Task<T> task) throws Exception {
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Callable<T>> calls = IntStream.range(0, n).<Callable<T>>mapToObj(i -> () -> task.run(i)).toList();
            List<T> results = new ArrayList<>();
            for (Future<T> f : pool.invokeAll(calls)) {
                results.add(f.get());
            }
            return results;
        }
    }
}
