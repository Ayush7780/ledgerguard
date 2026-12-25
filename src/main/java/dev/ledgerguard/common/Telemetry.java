package dev.ledgerguard.common;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.tracing.Tracer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

/** Business metrics: the questions an on-call engineer asks first. */
@Component
public class Telemetry {
    private final MeterRegistry meters;
    private final ObjectProvider<Tracer> tracer;

    Telemetry(MeterRegistry meters, ObjectProvider<Tracer> tracer, JdbcClient db) {
        this.meters = meters;
        this.tracer = tracer;
        meters.gauge("outbox.backlog", db, d -> d.sql("SELECT count(*) FROM outbox WHERE published_at IS NULL")
                .query(Long.class).single());
        meters.gauge("payments.unresolved", db, d -> d.sql("SELECT count(*) FROM payments WHERE status IN ('SUBMITTED', 'UNKNOWN')")
                .query(Long.class).single());
    }

    public void paymentOutcome(String outcome) {
        meters.counter("payments.outcome", "outcome", outcome).increment();
    }

    public void investigation(String engine, String action, long nanos, long inputTokens, long outputTokens, long rejections) {
        meters.timer("investigations", "engine", engine, "action", action).record(nanos, TimeUnit.NANOSECONDS);
        meters.counter("investigation.tokens", "direction", "input").increment(inputTokens);
        meters.counter("investigation.tokens", "direction", "output").increment(outputTokens);
        meters.counter("investigation.guardrail.rejections").increment(rejections);
    }

    /** The current span in W3C format, or null when nothing is being traced. */
    public String traceParent() {
        Tracer t = tracer.getIfAvailable();
        if (t == null || t.currentSpan() == null) {
            return null;
        }
        var context = t.currentSpan().context();
        return "00-" + context.traceId() + "-" + context.spanId() + (Boolean.TRUE.equals(context.sampled()) ? "-01" : "-00");
    }
}
