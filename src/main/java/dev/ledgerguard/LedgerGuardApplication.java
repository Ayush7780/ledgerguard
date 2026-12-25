package dev.ledgerguard;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.util.TimeZone;

@SpringBootApplication
@EnableScheduling
public class LedgerGuardApplication {
    public static void main(String[] args) {
        // The driver sends this zone to PostgreSQL, which may not know the host's name for it.
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        SpringApplication.run(LedgerGuardApplication.class, args);
    }
}
