package dev.ledgerguard.security;

import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;

/** Uses the configured secret, or a random one for this run. There is no default secret that could leak from the repository. */
public final class Secrets {
    private Secrets() {}

    public static byte[] orRandom(String configured, String name) {
        if (configured.isBlank()) {
            LoggerFactory.getLogger(Secrets.class).warn("{} is not set; using a random value until restart", name);
            byte[] random = new byte[32];
            new SecureRandom().nextBytes(random);
            return random;
        }
        byte[] secret = configured.getBytes(StandardCharsets.UTF_8);
        if (secret.length < 32) {
            throw new IllegalStateException(name + " must be at least 32 bytes");
        }
        return secret;
    }
}
