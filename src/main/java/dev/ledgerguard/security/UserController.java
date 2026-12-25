package dev.ledgerguard.security;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api")
class UserController {
    record Login(@NotBlank String username, @NotBlank String password) {}

    // BCrypt ignores everything after 72 bytes, so longer passwords are refused rather than silently cut.
    record NewUser(@NotBlank String username, @NotNull @Size(min = 12, max = 72) String password,
                   @NotNull Users.Role role, UUID merchantAccountId) {}

    private final Users users;

    UserController(Users users) {
        this.users = users;
    }

    @PostMapping("/login")
    Map<String, String> login(@Valid @RequestBody Login login) {
        return Map.of("token", users.login(login.username(), login.password()));
    }

    @PostMapping("/users")
    @ResponseStatus(HttpStatus.CREATED)
    void create(@Valid @RequestBody NewUser user) {
        users.create(user.username(), user.password(), user.role(), user.merchantAccountId());
    }
}
