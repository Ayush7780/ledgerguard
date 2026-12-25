package dev.ledgerguard.recon;

import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.List;

@RestController
@RequestMapping("/api")
class ReconciliationController {
    private final ReconciliationService recon;

    ReconciliationController(ReconciliationService recon) {
        this.recon = recon;
    }

    /** Body: one "reference,amount,narration" per line, amounts in paise. */
    @PostMapping(value = "/reconciliations", consumes = "text/csv")
    ReconciliationService.Summary reconcile(@RequestBody String csv, @RequestParam Instant from, @RequestParam Instant to) {
        return recon.reconcile(csv, from, to);
    }

    @GetMapping("/breaks")
    List<Break> breaks() {
        return recon.list();
    }
}
