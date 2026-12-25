package dev.ledgerguard.payment;

import dev.ledgerguard.common.ApiException;
import dev.ledgerguard.ledger.Ledger;
import dev.ledgerguard.security.Secrets;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api")
class PaymentController {
    record OpenAccount(@NotBlank String code, @PositiveOrZero long openingBalance) {}

    record CreatePayment(@NotNull UUID merchantAccountId, @NotBlank @Size(max = 140) String beneficiary,
                         @Positive long amount) {}

    record Callback(String eventId, String reference, String status) {}

    private final PaymentService payments;
    private final Ledger ledger;
    private final JsonMapper json;
    private final byte[] callbackSecret;

    PaymentController(PaymentService payments, Ledger ledger, JsonMapper json,
                      @Value("${ledgerguard.callback-secret}") String callbackSecret) {
        this.payments = payments;
        this.ledger = ledger;
        this.json = json;
        this.callbackSecret = Secrets.orRandom(callbackSecret, "BANK_CALLBACK_SECRET");
    }

    @PostMapping("/accounts")
    @ResponseStatus(HttpStatus.CREATED)
    Map<String, Object> openAccount(@Valid @RequestBody OpenAccount request) {
        return Map.of("id", ledger.openMerchantAccount(request.code(), request.openingBalance()));
    }

    @GetMapping("/accounts/{id}")
    Map<String, Object> account(@PathVariable UUID id, @AuthenticationPrincipal Jwt user) {
        requireOwner(user, id, "Account");
        return Map.of("id", id, "balance", ledger.balance(id));
    }

    @PostMapping("/payments")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Payment create(@RequestHeader("Idempotency-Key") String key, @Valid @RequestBody CreatePayment request,
                   @AuthenticationPrincipal Jwt user) {
        requireOwner(user, request.merchantAccountId(), "Account");
        return payments.create(request.merchantAccountId(), key, request.beneficiary(), request.amount());
    }

    @GetMapping("/payments/{id}")
    Payment payment(@PathVariable UUID id, @AuthenticationPrincipal Jwt user) {
        Payment payment = payments.get(id);
        requireOwner(user, payment.merchantAccountId(), "Payment");
        return payment;
    }

    /** Merchants see only their own data. Anything else looks missing, so ids cannot be probed. */
    private static void requireOwner(Jwt user, UUID merchant, String what) {
        if ("MERCHANT".equals(user.getClaimAsString("role")) && !merchant.toString().equals(user.getClaimAsString("merchant"))) {
            throw ApiException.notFound(what);
        }
    }

    /** The signature covers the raw body, so it is checked before anything is parsed. */
    @PostMapping("/bank/callbacks")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void callback(@RequestHeader("X-Signature") String signature, @RequestBody String body) {
        byte[] expected = HexFormat.of().formatHex(hmac(body)).getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(expected, signature.getBytes(StandardCharsets.UTF_8))) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "Bad signature");
        }
        Callback callback = json.readValue(body, Callback.class);
        boolean settled = switch (String.valueOf(callback.status())) {
            case "SETTLED" -> true;
            case "FAILED" -> false;
            default -> throw new ApiException(HttpStatus.BAD_REQUEST, "Unknown status");
        };
        payments.applyCallback(callback.eventId(), callback.reference(), settled);
    }

    private byte[] hmac(String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(callbackSecret, "HmacSHA256"));
            return mac.doFinal(body.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
