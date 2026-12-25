package dev.ledgerguard.investigation;

import dev.ledgerguard.investigation.InvestigationService.Investigation;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.UUID;

@RestController
@RequestMapping("/api")
class InvestigationController {
    /** The note is saved for future cases, so write what a colleague would need to know. */
    record Decision(@Size(max = 500) String note) {}

    private final InvestigationService investigations;

    InvestigationController(InvestigationService investigations) {
        this.investigations = investigations;
    }

    @PostMapping("/breaks/{id}/investigations")
    Investigation investigate(@PathVariable UUID id, Authentication user) {
        return investigations.investigate(id, user.getName());
    }

    @GetMapping("/breaks/{id}/investigations")
    List<Investigation> list(@PathVariable UUID id) {
        return investigations.forBreak(id);
    }

    @PostMapping("/investigations/{id}/approve")
    Investigation approve(@PathVariable UUID id, @Valid @RequestBody Decision decision, Authentication user) {
        return investigations.approve(id, user.getName(), decision.note() == null ? "" : decision.note());
    }

    @PostMapping("/investigations/{id}/reject")
    Investigation reject(@PathVariable UUID id, Authentication user) {
        return investigations.reject(id, user.getName());
    }
}
