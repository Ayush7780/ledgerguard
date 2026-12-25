package dev.ledgerguard.bank;

public interface BankGateway {
    enum Result { SETTLED, DECLINED }

    enum Inquiry { SETTLED, NOT_FOUND }

    /** @throws BankUnavailableException when the outcome is unknown. The money may or may not have moved. */
    Result pay(String reference, long amount, String beneficiary);

    /** Asks what happened to an earlier payment. Never moves money. */
    Inquiry inquire(String reference);

    class BankUnavailableException extends RuntimeException {
        public BankUnavailableException(String message) {
            super(message);
        }
    }
}
