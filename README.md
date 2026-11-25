# TrackwayPay

TrackwayPay is a payment processing sandbox for simulated INR payments. The API supports authorization, capture, cancellation and full refunds. Merchant access is isolated by the subject of a validated Keycloak access token, and payment writes are rate-limited per merchant in Redis. A separate Spring Boot worker uses Kafka to settle captured payments. Payment details include the timeline and balanced ledger postings. The [implementation plan](docs/implementation-plan.md) covers the dashboard, authentication, notifications and deployment.

## Run locally

### Full container demo

Run `docker compose --profile app up -d --build --wait` from the project root. Open http://127.0.0.1:5173 for the interactive demo or http://127.0.0.1:5173/dashboard for merchant sign-in. Run `node scripts/compose-smoke.mjs` to exercise the stack through the same URL. See the [release checklist](docs/deployment.md) for hosted configuration.

### Host-side development
Use Java 21, Maven 3.9+ and Docker Compose. Start PostgreSQL, Kafka, Redis and Keycloak, then run the API and worker in separate PowerShell windows.

```powershell
docker compose up -d --wait
mvn spring-boot:run
```

```powershell
$env:TRACKWAYPAY_SETTLEMENT_ENABLED = 'true'
$env:SPRING_MAIN_WEB_APPLICATION_TYPE = 'none'
mvn spring-boot:run
```

Flyway applies the database schema. The API binds to loopback. Change the local service addresses with `TRACKWAYPAY_DB_URL`, `TRACKWAYPAY_DB_USER`, `TRACKWAYPAY_DB_PASSWORD`, and `TRACKWAYPAY_KAFKA_BOOTSTRAP`.

## Merchant dashboard

In a third terminal, start the React dashboard with Node.js 22.12+ and npm.

```powershell
Set-Location frontend
npm ci
npm run dev
```

Open http://127.0.0.1:5173/dashboard and sign in. The dashboard shows the 100 most recent payments for the signed-in merchant and receives authenticated server-sent events and refreshes the current payment snapshot when it reconnects. Select a row to inspect the timeline and ledger postings. Use the Settlements view for captured or settled payments and the Ledger view for payments with journal entries.

The Vite server proxies `/api` to the local Spring Boot API. Set `TRACKWAYPAY_DEV_API` for a different local API address or `VITE_KEYCLOAK_URL` for another Keycloak server. Run `npm run build` for the frontend bundle and serve it behind a same-origin `/api` reverse proxy when hosting it.

## Sign in as a merchant

The local Keycloak realm is served at http://localhost:8081/realms/trackwaypay. Use the public OIDC client `trackwaypay-dashboard` with authorization code flow and PKCE (S256) and a localhost callback on port 5173. The realm includes two local demo accounts.

| Username | Local demo password |
|---|---|
| merchant-a | trackwaypay-local-a |
| merchant-b | trackwaypay-local-b |

Send the resulting access token in the `Authorization: Bearer <token>` header. The API validates the issuer, signature, expiry and `trackwaypay-api` audience. The token subject determines payment ownership. A payment that belongs to another merchant returns HTTP 404. Payments created before merchant isolation stay assigned to a reserved legacy sandbox owner.

The write limit defaults to 60 requests per merchant over 60 seconds. Set `TRACKWAYPAY_RATE_LIMIT_REQUESTS` and `TRACKWAYPAY_RATE_LIMIT_WINDOW` to override it (for example, `10` and `30s`). Excess writes return HTTP 429. If Redis is unavailable, payment writes return HTTP 503 and reads remain available.

## Try a payment

```powershell
$base = 'http://127.0.0.1:8080/api/payments'
$token = $env:TRACKWAYPAY_ACCESS_TOKEN
$authorization = @{
    Uri = $base
    Method = 'Post'
    ContentType = 'application/json'
    Headers = @{ Authorization = "Bearer $token"; 'Idempotency-Key' = [guid]::NewGuid().ToString() }
    Body = '{"orderReference":"ORDER-1001","amountPaise":100000}'
}
$payment = Invoke-RestMethod @authorization
$capture = @{
    Uri = "$base/$($payment.id)/capture"
    Method = 'Post'
    Headers = @{ Authorization = "Bearer $token"; 'Idempotency-Key' = [guid]::NewGuid().ToString() }
}
Invoke-RestMethod @capture
Invoke-RestMethod @capture
Invoke-RestMethod "$base/$($payment.id)" -Headers @{ Authorization = "Bearer $token" } | ConvertTo-Json -Depth 6
```

The same capture request and idempotency key return the original capture result. The details endpoint shows the current status and recorded ledger journals. To simulate an authorization timeout after commit, set `outcome` to `TIMEOUT_AFTER_AUTHORIZATION` and repeat the request with the same body and key after HTTP 504. The simulator also accepts `DECLINE`.

Use `POST /api/payments/{id}/cancel` before capture. Use `POST /api/payments/{id}/refund` after capture or settlement. Include a separate idempotency key for each operation. A refund before settlement reverses the capture. A refund after settlement records a separate merchant recovery receivable.

## Recovery demo

1. Stop the worker, then authorize and capture a new payment through the API. Its capture journal and settlement outbox entry commit together.
2. Start the worker. It publishes the pending event, consumes it and posts a simulated settlement. The payment details show one settlement journal.
3. The publisher records a successful send in PostgreSQL after Kafka acknowledges it. If it retries after Kafka already accepted an event, the worker deduplicates the event in the same transaction as the settlement posting.

## Live updates and demo store webhooks

The dashboard opens a bearer-authenticated SSE connection at `/api/payments/stream`. It receives a merchant-specific revision when committed payment or delivery state changes and refetches current data on reconnect. Keep proxy buffering disabled and allow connections to stay open for at least 55 seconds.

To enable outbound webhook delivery locally, set `TRACKWAYPAY_WEBHOOKS_SECRET` to the **same** random value of at least 32 characters in the API and worker terminals. Set `TRACKWAYPAY_WEBHOOKS_URL=http://127.0.0.1:8080/api/demo-store/webhooks` in the worker terminal. Restart both processes with those settings. Only the deployment operator configures the destination. Without a destination, events remain queued.

Authorize and capture a new payment and inspect **Webhook deliveries** in its detail panel. The demo store records the captured payment once, and the panel shows its receipt. Decline, settlement and refund events also have delivery records. Existing events from before this migration remain visible in the payment timeline.

Requests include a stable `eventId`, `TrackwayPay-Timestamp` (Unix seconds), and `TrackwayPay-Signature`. The signature is hex HMAC-SHA256 over the timestamp, a literal period, and the exact request bytes. The demo store verifies the signature and a five-minute timestamp window before storing the receipt. A repeated event returns success without inserting a second receipt.

The worker retries network failures, HTTP 408/429 and server errors with exponential backoff, up to five attempts. Permanent failures can be replayed from the payment detail panel. To test automated retry locally, point the worker at a receiver that returns HTTP 503 once and then forwards the signed request unmodified to the demo endpoint.
## Integration tests

Start a Redis instance and provide a separate PostgreSQL test database through `TRACKWAYPAY_DB_URL`, `TRACKWAYPAY_DB_USER`, and `TRACKWAYPAY_DB_PASSWORD`, then run `mvn verify`. Set `TRACKWAYPAY_REDIS_PORT` if Redis uses a non-default port. The HTTP suite uses locally signed test JWTs and the Kafka recovery tests start their own embedded broker. The integration tests are skipped without an explicit database URL.

## CI pipelines

GitHub Actions runs backend integration tests and a full Docker Compose smoke test. For a Jenkins controller and Linux agent, follow the [Jenkins setup guide](docs/jenkins.md).

## Load test

See the [local benchmark results](docs/benchmark.md) for the measured baseline and its scope.

Use a dedicated sandbox database and a fresh demo merchant access token. Raise the per-merchant write limit for this isolated run so the test measures API processing. Each iteration authorizes and captures one payment. Kafka settlement throughput is measured separately.

```powershell
$env:TRACKWAYPAY_BASE_URL = 'http://127.0.0.1:8080'
$env:TRACKWAYPAY_PAYMENT_RATE = '25'
$env:TRACKWAYPAY_DURATION = '30s'
k6 run --quiet benchmarks/payment-flow.js
```

Set `TRACKWAYPAY_ACCESS_TOKEN` in that terminal before running k6. The JSON summary records completed captures/sec, HTTP requests/sec, latency, errors and dropped iterations.