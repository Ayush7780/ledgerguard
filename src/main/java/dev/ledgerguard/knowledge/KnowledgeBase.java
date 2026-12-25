package dev.ledgerguard.knowledge;

import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.embedding.onnx.allminilml6v2q.AllMiniLmL6V2QuantizedEmbeddingModel;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Runbooks and past decisions, searched by meaning and by exact words. The embedding model runs inside
 * this process, so no text leaves the server and search works without any account.
 */
@Service
public class KnowledgeBase {
    private final JdbcClient db;
    private final EmbeddingModel embeddings = new AllMiniLmL6V2QuantizedEmbeddingModel();

    KnowledgeBase(JdbcClient db) {
        this.db = db;
    }

    @EventListener(ApplicationReadyEvent.class)
    void loadRunbooks() throws IOException {
        for (Resource file : new PathMatchingResourcePatternResolver().getResources("classpath:runbooks/*.md")) {
            save("RUNBOOK", file.getFilename(), file.getContentAsString(StandardCharsets.UTF_8));
        }
    }

    /**
     * Remembers an approved decision. It stores only our own enums and the approver's note, never the bank's
     * narration or the model's summary. Otherwise injected text could be saved here and mislead later cases.
     */
    public void rememberCase(String caseId, String breakType, String rootCause, String action, String approverNote) {
        save("CASE", caseId, "Past case: " + words(breakType) + ". Cause: " + words(rootCause)
                + ". Approved action: " + action + "." + (approverNote.isBlank() ? "" : " Approver's note: " + approverNote));
    }

    /**
     * Hybrid search. Vectors find paraphrases, full text finds exact terms, and reciprocal rank fusion merges
     * the two rankings without having to compare their unrelated scores.
     */
    public List<Map<String, Object>> search(String query, int limit) {
        return db.sql("""
                        WITH by_meaning AS (
                            SELECT id, row_number() OVER (ORDER BY embedding <=> :vector::vector) AS rank
                            FROM knowledge ORDER BY embedding <=> :vector::vector LIMIT 20),
                        terms AS (SELECT replace(plainto_tsquery('english', :query)::text, '&', '|')::tsquery AS q),
                        by_words AS (
                            SELECT id, row_number() OVER (ORDER BY ts_rank(words, q) DESC) AS rank
                            FROM knowledge, terms WHERE words @@ q ORDER BY rank LIMIT 20)
                        SELECT 'doc:' || k.id AS evidence_id, k.kind, k.source, k.body
                        FROM knowledge k LEFT JOIN by_meaning m USING (id) LEFT JOIN by_words w USING (id)
                        WHERE m.id IS NOT NULL OR w.id IS NOT NULL
                        ORDER BY coalesce(1.0 / (60 + m.rank), 0) + coalesce(1.0 / (60 + w.rank), 0) DESC, k.id
                        LIMIT :limit""")
                .param("vector", embed(query)).param("query", query).param("limit", limit)
                .query().listOfRows();
    }

    private void save(String kind, String source, String body) {
        db.sql("""
                        INSERT INTO knowledge (kind, source, body, embedding) VALUES (?, ?, ?, ?::vector)
                        ON CONFLICT (source) DO UPDATE SET body = excluded.body, embedding = excluded.embedding""")
                .params(kind, source, body, embed(body)).update();
    }

    private String embed(String text) {
        return Arrays.toString(embeddings.embed(text).content().vector());
    }

    private static String words(String enumName) {
        return enumName.toLowerCase().replace('_', ' ');
    }
}
