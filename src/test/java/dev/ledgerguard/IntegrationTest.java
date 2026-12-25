package dev.ledgerguard;

import dev.ledgerguard.ledger.Ledger;
import dev.ledgerguard.payment.Payment;
import dev.ledgerguard.payment.PaymentService;
import org.junit.jupiter.api.AfterEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.lifecycle.Startables;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.time.Duration;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;

/** Runs against real PostgreSQL and Kafka. The money invariants are checked after every single test. */
@SpringBootTest(properties = {"ledgerguard.ai.mode=rules", "ledgerguard.callback-secret=" + IntegrationTest.CALLBACK_SECRET})
@AutoConfigureMockMvc
public abstract class IntegrationTest {
    protected static final String CALLBACK_SECRET = "callback-secret-used-only-by-the-tests";

    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:pg17").asCompatibleSubstituteFor("postgres"));
    @ServiceConnection
    static final KafkaContainer KAFKA = new KafkaContainer("apache/kafka:3.9.1");

    static {
        Startables.deepStart(POSTGRES, KAFKA).join();
    }

    @Autowired protected JdbcClient db;
    @Autowired protected Ledger ledger;
    @Autowired protected PaymentService payments;
    @Autowired protected MockMvc http;

    protected UUID merchant(long balance) {
        return ledger.openMerchantAccount("M-" + UUID.randomUUID(), balance);
    }

    protected static RequestPostProcessor as(String role, UUID merchant) {
        return jwt().jwt(token -> {
            token.subject("test-" + role).claim("role", role);
            if (merchant != null) {
                token.claim("merchant", merchant.toString());
            }
        }).authorities(new SimpleGrantedAuthority("ROLE_" + role));
    }

    protected Payment pay(UUID merchant, String beneficiary, long amount) {
        return payments.create(merchant, UUID.randomUUID().toString(), beneficiary, amount);
    }

    protected void awaitStatus(UUID payment, Payment.Status status) {
        await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(50))
                .until(() -> payments.get(payment).status() == status);
    }

    @AfterEach
    void moneyIsConserved() {
        assertThat(db.sql("SELECT coalesce(sum(amount), 0) FROM postings").query(Long.class).single()).isZero();
        assertThat(db.sql("""
                SELECT count(*) FROM accounts a WHERE type = 'MERCHANT'
                AND balance <> (SELECT coalesce(sum(amount), 0) FROM postings WHERE account_id = a.id)""")
                .query(Long.class).single()).as("cached balances that disagree with the ledger").isZero();
    }
}
