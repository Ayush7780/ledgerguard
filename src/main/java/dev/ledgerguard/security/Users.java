package dev.ledgerguard.security;

import dev.ledgerguard.common.ApiException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

@Service
public class Users {
    public enum Role { MERCHANT, OPERATOR, APPROVER, ADMIN }

    private record User(String username, String passwordHash, Role role, UUID merchantAccountId) {}

    private final JdbcClient db;
    private final PasswordEncoder passwords;
    private final JwtEncoder jwt;
    private final String adminPassword;
    private final String decoyHash;

    Users(JdbcClient db, PasswordEncoder passwords, JwtEncoder jwt,
          @Value("${ledgerguard.admin-password}") String adminPassword) {
        this.db = db;
        this.passwords = passwords;
        this.jwt = jwt;
        this.adminPassword = adminPassword;
        this.decoyHash = passwords.encode(UUID.randomUUID().toString());
    }

    /** Creates the first administrator, who then creates everyone else. */
    @EventListener(ApplicationReadyEvent.class)
    void createFirstAdmin() {
        if (!adminPassword.isBlank()) {
            db.sql("INSERT INTO users (username, password_hash, role) VALUES ('admin', ?, 'ADMIN') ON CONFLICT DO NOTHING")
                    .param(passwords.encode(adminPassword)).update();
        }
    }

    public void create(String username, String password, Role role, UUID merchant) {
        if ((role == Role.MERCHANT) != (merchant != null)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "Only MERCHANT users have a merchantAccountId");
        }
        try {
            db.sql("INSERT INTO users (username, password_hash, role, merchant_account_id) VALUES (:u, :p, :r, :m)")
                    .param("u", username).param("p", passwords.encode(password)).param("r", role.name())
                    .param("m", merchant, java.sql.Types.OTHER).update();
        } catch (DuplicateKeyException e) {
            throw ApiException.conflict("Username is taken");
        }
    }

    public String login(String username, String password) {
        var user = db.sql("SELECT username, password_hash, role, merchant_account_id FROM users WHERE username = ?")
                .param(username).query(User.class).optional();
        // Always hash, so response time does not reveal which usernames exist.
        boolean matches = passwords.matches(password, user.map(User::passwordHash).orElse(decoyHash));
        if (user.isEmpty() || !matches) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "Wrong username or password");
        }
        return token(username, user.get().role(), user.get().merchantAccountId());
    }

    public String token(String username, Role role, UUID merchant) {
        Instant now = Instant.now();
        var claims = JwtClaimsSet.builder().subject(username).claim("role", role.name())
                .issuedAt(now).expiresAt(now.plus(Duration.ofHours(1)));
        if (merchant != null) {
            claims.claim("merchant", merchant.toString());
        }
        return jwt.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims.build())).getTokenValue();
    }
}
