package dev.ledgerguard.payment;

import dev.ledgerguard.bank.BankGateway;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.UUID;

/** Talks to the bank. Network calls stay outside database transactions. */
@Component
class PaymentProcessor {
    private final PaymentService payments;
    private final PaymentStore store;
    private final BankGateway bank;

    PaymentProcessor(PaymentService payments, PaymentStore store, BankGateway bank) {
        this.payments = payments;
        this.store = store;
        this.bank = bank;
    }

    @KafkaListener(topics = PaymentService.SUBMIT_TOPIC, concurrency = "3")
    void submit(String paymentId) {
        UUID id = UUID.fromString(paymentId);
        if (!payments.claimForSubmission(id)) {
            return;
        }
        Payment payment = payments.get(id);
        try {
            switch (bank.pay(payment.bankReference(), payment.amount(), payment.beneficiary())) {
                case SETTLED -> payments.settle(id, "Bank response");
                case DECLINED -> payments.fail(id, "Declined by bank");
            }
        } catch (BankGateway.BankUnavailableException e) {
            // Retrying could pay twice. Record the doubt and ask the bank later.
            payments.markUnknown(id, e.getMessage());
        }
    }

    @Scheduled(fixedDelayString = "${ledgerguard.status-poll-delay-ms}")
    void checkUnknownPayments() {
        for (Payment payment : store.claimForStatusCheck(50)) {
            try {
                // NOT_FOUND is not proof of failure: the request may still be in flight.
                // It stays UNKNOWN until reconciliation, where a person decides.
                if (bank.inquire(payment.bankReference()) == BankGateway.Inquiry.SETTLED) {
                    payments.settle(payment.id(), "Bank status inquiry");
                }
            } catch (BankGateway.BankUnavailableException e) {
                // Already rescheduled with backoff when claimed.
            }
        }
    }
}
