package dev.ledgerguard.knowledge;

import dev.ledgerguard.IntegrationTest;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;

import static org.assertj.core.api.Assertions.assertThat;

class KnowledgeBaseTest extends IntegrationTest {
    @Autowired KnowledgeBase knowledge;

    /** Queries are worded differently from the runbooks on purpose. */
    @ParameterizedTest
    @CsvSource({
            "bank took a commission out of the transfer, bank-fee.md",
            "the money was sent back to us after being paid, bank-reversal.md",
            "same instruction executed two times, duplicate-payment.md",
            "our reference was cut off on the statement, garbled-reference.md",
            "large transfer arrived as several smaller ones, split-payment.md",
            "possible fraud: money left the account and nobody knows why, unrecognised-debit.md",
            "sent just before midnight so it is not in the report yet, statement-cutoff.md"})
    void findsTheRightRunbookInTheTopThree(String query, String expected) {
        assertThat(knowledge.search(query, 3)).extracting(row -> row.get("source")).contains(expected);
    }
}
