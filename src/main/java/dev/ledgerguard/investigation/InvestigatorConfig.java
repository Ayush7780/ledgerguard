package dev.ledgerguard.investigation;

import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import tools.jackson.databind.json.JsonMapper;

@Configuration
class InvestigatorConfig {
    @Bean
    @Primary
    Investigator investigator(RuleInvestigator rules, JsonMapper json,
                              @Value("${ledgerguard.ai.mode}") String mode,
                              @Value("${ledgerguard.ai.model}") String model,
                              @Value("${ledgerguard.ai.max-turns}") int maxTurns) {
        String key = System.getenv("ANTHROPIC_API_KEY");
        boolean useClaude = switch (mode) {
            case "claude" -> true;
            case "rules" -> false;
            case "auto" -> key != null && !key.isBlank();
            default -> throw new IllegalArgumentException("ledgerguard.ai.mode must be auto, claude or rules");
        };
        LoggerFactory.getLogger(getClass()).info("Investigations use {}", useClaude ? model : "the rule engine");
        return useClaude ? new ClaudeInvestigator(AnthropicOkHttpClient.fromEnv(), model, maxTurns, json) : rules;
    }
}
