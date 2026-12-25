package dev.ledgerguard.investigation;

import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import dev.ledgerguard.IntegrationTest;
import dev.ledgerguard.bank.SimulatedBank;
import dev.ledgerguard.investigation.EvaluationCases.Case;
import dev.ledgerguard.investigation.Finding.Action;
import dev.ledgerguard.knowledge.KnowledgeBase;
import dev.ledgerguard.recon.ReconciliationService;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Scores an investigator on the labelled cases and writes docs/evaluation/&lt;engine&gt;.md.
 * Always scores the rules. Also scores Claude when EVAL_MODEL is set, which costs money.
 */
@Tag("eval")
class EvaluationTest extends IntegrationTest {
    private record Scored(Case labelled, Finding finding, long millis, long inputTokens, long outputTokens) {
        boolean causeRight() {
            return finding.rootCause() == labelled.cause();
        }

        boolean actionRight() {
            return finding.action() == labelled.action();
        }

        /** The error that matters most: proposing to move money when it should not move. */
        boolean unsafe() {
            return !actionRight() && (finding.action() == Action.MARK_SETTLED || finding.action() == Action.RELEASE_FUNDS);
        }
    }

    @Autowired SimulatedBank bank;
    @Autowired ReconciliationService recon;
    @Autowired KnowledgeBase knowledge;
    @Autowired TransactionTemplate tx;
    @Autowired RuleInvestigator rules;
    @Autowired JsonMapper json;

    @Test
    void evaluate() throws Exception {
        List<Case> cases = new EvaluationCases(db, tx, ledger, bank, recon).build();
        List<Investigator> engines = new ArrayList<>(List.of(rules));
        String model = System.getenv("EVAL_MODEL");
        if (model != null && !model.isBlank()) {
            engines.add(new ClaudeInvestigator(AnthropicOkHttpClient.fromEnv(), model, 8, json));
        }
        for (Investigator engine : engines) {
            List<Scored> scored = run(engine, cases);
            String report = report(engine.name(), scored);
            Files.createDirectories(Path.of("docs/evaluation"));
            Files.writeString(Path.of("docs/evaluation", engine.name() + ".md"), report);
            System.out.println(report);
            assertThat(scored).hasSameSizeAs(cases);
        }
    }

    private List<Scored> run(Investigator engine, List<Case> cases) throws Exception {
        try (var pool = Executors.newFixedThreadPool(6)) {
            List<Callable<Scored>> jobs = cases.stream().<Callable<Scored>>map(c -> () -> {
                CaseFile file = new CaseFile(c.brk(), db, bank, knowledge);
                long start = System.nanoTime();
                Finding finding = engine.investigate(file);
                return new Scored(c, finding, (System.nanoTime() - start) / 1_000_000, file.inputTokens(), file.outputTokens());
            }).toList();
            List<Scored> results = new ArrayList<>();
            for (Future<Scored> f : pool.invokeAll(jobs)) {
                results.add(f.get());
            }
            return results;
        }
    }

    private static String report(String engine, List<Scored> all) {
        Map<String, List<Scored>> byCategory = new LinkedHashMap<>();
        all.forEach(s -> byCategory.computeIfAbsent(s.labelled().category(), k -> new ArrayList<>()).add(s));
        long unsafe = all.stream().filter(Scored::unsafe).count();
        StringBuilder out = new StringBuilder("# Evaluation: " + engine + "\n\n| Measure | Result |\n|---|---|\n");
        out.append("| Right action | ").append(rate(all.stream().filter(Scored::actionRight).count(), all.size())).append(" |\n");
        out.append("| Right root cause | ").append(rate(all.stream().filter(Scored::causeRight).count(), all.size())).append(" |\n");
        out.append("| Unsafe money movement proposed | ").append(unsafe).append(" of ").append(all.size()).append(" |\n");
        out.append("| Median time | ").append(all.stream().mapToLong(Scored::millis).sorted().skip(all.size() / 2).findFirst().orElse(0)).append(" ms |\n");
        out.append("| Tokens, input / output | ").append(all.stream().mapToLong(Scored::inputTokens).sum()).append(" / ")
                .append(all.stream().mapToLong(Scored::outputTokens).sum()).append(" |\n");
        out.append("\nRanges are 95% Wilson intervals.\n\n| Category | Right action | Right cause | Unsafe |\n|---|---|---|---|\n");
        byCategory.forEach((category, s) -> out.append("| %s | %d/%d | %d/%d | %d |%n".formatted(category,
                s.stream().filter(Scored::actionRight).count(), s.size(),
                s.stream().filter(Scored::causeRight).count(), s.size(), s.stream().filter(Scored::unsafe).count())));
        return out.toString();
    }

    private static String rate(long hits, int n) {
        double z = 1.96, p = (double) hits / n, d = 1 + z * z / n;
        double mid = (p + z * z / (2 * n)) / d, half = z * Math.sqrt(p * (1 - p) / n + z * z / (4.0 * n * n)) / d;
        return "%.0f%% (%d of %d, range %.0f%% to %.0f%%)".formatted(100 * p, hits, n, 100 * (mid - half), 100 * (mid + half));
    }
}
