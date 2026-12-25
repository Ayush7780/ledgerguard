# LedgerGuard

[![CI](https://github.com/Ayush7780/ledgerguard/actions/workflows/ci.yml/badge.svg)](https://github.com/Ayush7780/ledgerguard/actions/workflows/ci.yml)

A payout engine that stays correct when the bank does not, with an AI agent that investigates mismatches and is never able to move money on its own.

**Java 21 · Spring Boot 4 · PostgreSQL + pgvector · Kafka · Claude · OpenTelemetry + Grafana · Docker**

## The problem

You send a payout and the bank times out. Did the money move? Retry, and you might pay twice. Refund, and you might lose it. LedgerGuard treats "we don't know" as a real state, finds out safely, and gives a person the evidence for whatever is left.

## How it works

**Paying safely**

```mermaid
flowchart TB
    API[Payout API] -->|one transaction| DB[(Payment, ledger, outbox)]
    DB --> Kafka[Outbox relay and Kafka]
    Kafka --> Worker[Payment worker]
    Worker <-->|pay once, then only ask| Bank[Unreliable bank]
    Worker -->|settle, release or mark unknown| DB
```

**Investigating what is left**

```mermaid
flowchart TB
    Recon[Reconcile bank statement with ledger] --> Break[Mismatch]
    Break --> Agent[AI agent with read-only tools]
    Knowledge[(Runbooks and past cases)] --> Agent
    Agent --> Policy{Policy check}
    Policy -->|rejected| Agent
    Policy -->|proposal| Person[Second person approves]
    Person --> Java[Java rechecks and updates the ledger]
```

| Failure | What protects the money |
|---|---|
| Client retries a request | Unique idempotency key. The same key with different content is rejected |
| Two payouts race for the last rupee | Balance check and debit are one SQL statement |
| Crash between saving and publishing | Transactional outbox |
| Kafka delivers twice | Compare-and-set state change, so one worker wins |
| Bank times out | Payment becomes `UNKNOWN`. The bank is asked, never paid again |
| Duplicate or forged callback | Event id deduplication and an HMAC signature |
| A bug writes bad accounting | PostgreSQL triggers reject unbalanced or edited entries |

## Why the AI agent is safe to use

The agent decides which evidence to read and explains what happened. It cannot act:

- **Read-only tools.** Those that read case data take no arguments. The server fixes the scope to one break, so the model cannot request other data.
- **Citations are verified.** A finding that cites evidence no tool returned is sent back.
- **Actions are limited by the type of break.** Bank narrations are untrusted text. One test plants an injection in a narration and scripts a model that obeys it. The policy still blocks the refund.
- **A second person approves, and Java executes.** Whoever requested the investigation cannot approve it, which the database also enforces. Conditions are checked again at approval, because the bank may have paid in the meantime.
- **Its memory cannot be poisoned by a bank narration.** Approved cases are saved for later searches, but only as our own categories and the approver's note, never the narration or the model's text.
- **It fails safe.** No conclusion means escalation. If the model is down, a rule engine takes over.

## Does the AI help?

`EvaluationTest` scores investigators on 78 labelled mismatches in 13 categories, including garbled references, split payments, reversals and prompt injections. It reports accuracy with confidence ranges, tokens, time, and the number that matters most: how often an investigator proposes moving money when it should not.

| | Right action | Right root cause | Unsafe proposals |
|---|---|---|---|
| Rule engine | 85% | 50% | 0 of 78 |
| Claude | not measured yet | not measured yet | not measured yet |

The rules already choose safe actions. They cannot explain half of the cases, and that is the gap the agent has to close. Details are in [docs/evaluation](docs/evaluation).

The cases are synthetic: 13 templates with 6 variations each, labelled from the runbooks the agent can search. Good scores here do not guarantee good scores on real bank data.

```bash
./mvnw test -Dgroups=eval -DexcludedGroups=none                               # rules only, free
EVAL_MODEL=claude-opus-5-6 ./mvnw test -Dgroups=eval -DexcludedGroups=none    # also Claude, billed
```

## Run it

Needs Docker.

```bash
docker compose --profile full up -d --build
```

- http://localhost:8088 is the demo. Send payouts, wait a few seconds, reconcile and investigate as the operator, then approve as the approver.
- http://localhost:3000/d/ledgerguard is the Grafana dashboard. Traces are under Explore, Tempo.
- http://localhost:8088/swagger-ui.html is the API documentation.

This uses the rule engine and needs no account. To investigate with Claude (API usage is billed), set `ANTHROPIC_API_KEY` before starting. To run the app from source with Java 21 instead:

```bash
docker compose --profile observability up -d
ant auth login   # or set ANTHROPIC_API_KEY, ant CLI: https://platform.claude.com/docs/en/cli-sdks-libraries/cli/quickstart
AI_MODE=claude ./mvnw spring-boot:run -Dspring-boot.run.profiles=demo,observability
```

Outside the demo profile there is no password-free sign-in. Set `ADMIN_PASSWORD` to create the first user, plus `JWT_SECRET` and `BANK_CALLBACK_SECRET`.

## Tests

```bash
./mvnw verify
```

32 tests run against real PostgreSQL and Kafka in containers. After every integration test, the suite checks that all postings sum to zero and every cached balance matches the ledger. The agent loop runs through the real Anthropic SDK against a scripted local server, so tests need no API key.

## Measured performance

On one Apple Silicon laptop, with every container sharing the machine and an instant simulated bank:

| | |
|---|---|
| Load | 200 payouts per second for 20 seconds, 4,001 in total |
| API response time | 1.6 ms median, 55 ms at the 99th percentile |
| Request to settled | 0.13 s median, 0.36 s at the 99th percentile |
| Failed, lost or paid twice | 0 |
| Reconciling about 100,000 statement lines | about 2 seconds |

This shows the system keeping up at that rate, not its limit. Repeat it with:

```bash
docker run --rm -i --network ledgerguard_default -e BASE_URL=http://app:8088 grafana/k6 run - < ops/load/payments.js
```

## Design decisions

- **SQL instead of JPA.** Correctness here depends on exact statements: conditional updates, `SKIP LOCKED` and `ON CONFLICT`.
- **No Redis.** Idempotency has to commit together with the payment, so it belongs in the same database.
- **System account balances are not cached.** Otherwise every payout would queue for one clearing-account row.
- **Hybrid search.** Vectors find paraphrases, full text finds exact terms, and rank fusion merges them.
- **Embeddings run inside the app**, so case data is not sent to an embedding service.
- **The trace context is stored in the outbox**, so one trace covers the API request and the later bank call.
- **At-least-once delivery with idempotent handling**, rather than relying on exactly-once delivery.

## Limitations

- The bank is simulated. Its failures are chosen by beneficiary prefix (see `SimulatedBank`).
- The live model has not been evaluated yet.
- Login has no rate limiting, and tokens cannot be revoked before they expire after an hour.
- One currency.
