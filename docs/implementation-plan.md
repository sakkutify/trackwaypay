# TrackwayPay implementation plan

TrackwayPay is a deployed payments sandbox for merchants. A merchant signs in, creates a simulated INR payment, tracks authorization, capture and settlement, and issues a refund. The dashboard shows how the transaction progressed and how it was posted to the ledger. A demo store receives a signed webhook and marks the order paid after capture.

**GitHub owner supplied by Saket** [sakkutify](https://github.com/sakkutify)  
**Proposed repository** `sakkutify/trackwaypay`  
**Implementation owner** Codex  
**Estimate** 8–12 working days, with the first working backend flow in 2–3. Hosted verification depends on access to a deployment account and infrastructure.

## 1. Scope

- V1 supports simulated INR payments, one full capture per payment, one full refund, cancellation before capture, and simulated settlement. Store amounts as integer paise.
- The built-in simulator supports approval, decline and a timeout after processing. Use synthetic order and payment data throughout.
- The merchant receives live dashboard updates and can subscribe a connected store to webhooks. The hosted demo includes a controlled store receiver that displays the resulting order status.
- Razorpay Test Mode, partial captures or refunds, multiple currencies, and email or WhatsApp notifications are follow-on work.

## 2. User experience

Use the revised light dashboard mockup as visual direction and apply TrackwayPay branding. Build the v1 navigation around **Payments**, **Settlements** and **Ledger**.

| Screen | Working behavior |
|---|---|
| Sign-in | Keycloak sign-in and a seeded demo merchant account. |
| Payments | Search and filter payments, create a simulator payment, and select a payment to inspect details. |
| Payment details | Show amount, order reference, current status, event timeline, capture or cancel when authorized, and refund when eligible. |
| Settlements | Show pending captures and completed simulated payouts, with links to payment details. |
| Ledger | Show debit and credit entries grouped by payment and posting type. |
| Demo store | Show whether an order is unpaid or paid and display verified webhook deliveries, including retries. |

## 3. Architecture

| Component | Role |
|---|---|
| React + TypeScript | Merchant dashboard and demo store page. |
| Java + Spring Boot | Payment API, simulator, state transitions and live-update endpoint. |
| PostgreSQL + Flyway | Payment state, ledger, timeline, idempotency results, outbox, consumer deduplication and webhook delivery history. |
| Kafka | Asynchronous settlement and notifications. Publish with payment ID as the partition key. |
| Redis | Per-merchant rate limiting for payment writes. PostgreSQL remains the transaction source of truth. |
| Keycloak + Spring Security | OIDC login with authorization code and PKCE. JWT validation and merchant-scoped API access. |
| Docker Compose | Run the dashboard, API, worker, PostgreSQL, Kafka, Redis, Keycloak and demo receiver locally. |
| Testcontainers + k6 + GitHub Actions | Integration tests, load measurements and continuous integration. |

```mermaid
flowchart LR
    Merchant --> Dashboard["React merchant dashboard"]
    Dashboard -->|"REST + SSE"| API["Spring Boot API"]
    Dashboard -->|"OIDC sign-in"| Keycloak
    API --> Redis["Redis rate limits"]
    API --> DB["PostgreSQL: state, ledger, outbox"]
    DB --> Relay["Outbox publisher"]
    Relay --> Kafka
    Kafka --> Worker["Spring Boot worker"]
    Worker --> DB
    Worker -->|"Signed webhook"| Store["Demo store backend"]
```

Keep API and worker in one repository with separate run profiles. Start with Docker Compose and package both as containers for deployment.

## 4. Payment, ledger and consistency

1. **Authorize.** Create an attempt linked to the merchant and order. The simulator approves or declines the hold. A timeout-after-processing test exercises safe retry.
2. **Capture.** Lock the payment row while checking for an eligible authorization. Commit the capture, balanced journal, timeline and outbox event in one PostgreSQL transaction.
3. **Settle.** A Kafka consumer posts a simulated payout and records the settlement. Retrying the same event must not post the payout twice.
4. **Cancel or refund.** Cancellation releases an authorization before capture. A full refund after capture adds a new journal. Keep refund status and settlement history visible separately so that a post-settlement refund preserves the original payout record.

Suggested core tables are `merchants`, `payments`, `payment_events`, `idempotency_requests`, `ledger_journals`, `ledger_entries`, `outbox_events`, `processed_events` and `webhook_deliveries`.

- Put a unique constraint on merchant, operation and idempotency key. Keep a normalized request fingerprint. A retry with the same request returns the recorded result. Reusing a key with a different request returns `409`.
- Serialize competing state changes with row locking and enforce uniqueness for each one-time financial posting. A capture racing a cancel or a refund racing settlement must have a deterministic outcome.
- Enforce balanced journals, write entries atomically and treat posted entries as append-only. Capture debits processor receivable and credits merchant payable. Settlement clears the receivable and payable in the simulator. A pre-settlement refund reverses the capture. A post-settlement refund creates a merchant recovery receivable and a simulated refund disbursement.
- Use an at-least-once outbox publisher. The consumer commits its business changes and event deduplication record together before acknowledging Kafka. Test a restart between the database commit and acknowledgment.
- Expose payment transitions through REST endpoints for create, list, get, capture, cancel and refund. Require an idempotency key on write operations and derive merchant identity from the authenticated principal.

## 5. Merchant notifications

| Channel | Behavior |
|---|---|
| Dashboard | Send merchant-scoped SSE notifications when a payment changes. On reconnect, refetch persisted state so missed events do not leave stale status. Use an authenticated streaming request with the merchant access token. |
| Store webhook | Deliver events such as `payment.captured`, `payment.failed`, `payment.settled` and `payment.refunded`. Sign the timestamp and raw body using HMAC-SHA256. Include a stable event ID. |
| Retry and recovery | Persist attempt count, next attempt, response status and outcome. Retry timeouts, `429` and server errors with bounded backoff. Support replay after retries are exhausted. The store deduplicates by event ID before marking the order paid. |

The public demo uses the built-in receiver at a deployment-configured destination. Include a switch to make the receiver temporarily return an error and show the subsequent retry and recovery.

## 6. Build sequence

| Phase | Work | Acceptance check |
|---|---|---|
| Days 1–3 | Bootstrap repository, database migrations, simulator, authorize, capture and ledger. | A ₹1,000 payment creates one balanced capture journal. Concurrent capture and repeated requests cannot double-post. |
| Days 4–6 | Add cancel/refund, Kafka settlement, outbox, replay, OIDC and Redis rate limits. | Restart the worker during processing. Settlement recovers once. Cross-merchant access is rejected and excess requests receive `429`. |
| Days 7–9 | Build dashboard, settlement and ledger screens, SSE, and signed demo store webhooks. | Browser walkthrough covers payment creation, status updates, decline, refund and a receiver outage followed by successful delivery. |
| Days 10–12 | Package containers, add CI, deploy the sandbox, smoke-test it, run k6, and finish documentation. | Hosted demo works in a fresh browser. README reproduces local setup, tests, failure demo and benchmark. |

## 7. Test and benchmark checklist

- Verify happy path, decline, cancellation, refund before and after settlement, and invalid state transitions.
- Retry an authorization after an ambiguous timeout. Retry capture concurrently and after a successful response. Verify one payment outcome and one capture journal.
- Test publisher failure, redelivery, worker restart, duplicate webhook delivery and receiver recovery.
- Test merchant isolation on payment details, list, ledger, settlements and live updates. Validate webhook signatures and verify the receiver rejects tampered payloads.
- Run k6 against a controlled environment. Record API requests/sec, p95 and p99 latency, error rate and completed payments/sec as separate metrics. Record workload, run duration and infrastructure. Use measured results in the résumé.

## 8. GitHub and deployment

- Proposed repo ownership is `sakkutify/trackwaypay`. Confirm availability and authenticated access when creating the repository. Browser sign-in alone does not verify access through an API or CLI.
- Start the repository private during development. Include source, migrations, Docker Compose, example environment configuration, CI workflows, test fixtures, k6 scripts, architecture diagram and README. Keep secrets in deployment or CI settings. Publish the public portfolio repository once it is ready to share.
- Use a container host with HTTPS for the dashboard and API, a continuously running worker, and hosted PostgreSQL, Kafka, Redis and OIDC services. Select the provider at deployment based on available accounts and budget.
- Configure OAuth redirect URLs, allowed origins, webhooks, health checks and persistent storage in the target environment. Demo login and synthetic seed data must be usable from a fresh browser session.
- CI runs backend and frontend checks and integration tests on changes. Smoke-test the hosted flow after deployment.

## 9. Definition of done

- [ ] Live merchant dashboard and demo store open from shareable HTTPS URLs.
- [ ] Demo merchant can create, capture, settle and refund a simulated payment.
- [ ] Retrying a payment request, restarting the worker and replaying a notification preserve the expected ledger and store state.
- [ ] Dashboard updates live and the connected store receives signed webhook events.
- [ ] GitHub repository includes reproducible setup, an architecture diagram and documented failure scenarios.
- [ ] Load-test report includes measured numbers and reproduction steps.
- [ ] Résumé bullets describe the shipped features and measured results.

**Interview walkthrough** Create a ₹1,000 payment, retry it, restart the settlement worker, and inspect the timeline and single capture journal. Temporarily fail the demo store receiver, then show a successful signed retry and the order becoming paid. Issue a refund and inspect its separate ledger journal.
