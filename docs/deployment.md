# TrackwayPay release checklist

## Local container demo

Use a Docker Engine that can run Linux containers and Docker Compose v2. Start the full sandbox from the repository root.

```sh
docker compose --profile app up -d --build --wait
node scripts/compose-smoke.mjs
```

The public demo is at http://127.0.0.1:5173 and the merchant dashboard is at http://127.0.0.1:5173/dashboard. Local Keycloak is at http://localhost:8081. The Compose smoke test signs in as two demo merchants and checks isolation, request retries, Kafka settlement, refund, ledger entries and signed webhook receipts. The same check runs in GitHub Actions. For development with a host-side API and Vite, use `docker compose up -d --wait` to start only the infrastructure. The two modes use the same host ports.

## Hosted demo

Run containers on a Linux host or a platform that supports long-running API and worker processes. Configure the following in the hosting account before opening the sandbox to public traffic.

| Component | Hosting requirements |
|---|---|
| Dashboard | HTTPS and a same-origin reverse proxy for `/api/`. Disable buffering for SSE and allow connections to stay open for at least 55 seconds. Rebuild the frontend with `VITE_KEYCLOAK_URL` set to the hosted identity service. |
| API | Bind to the container network. Configure PostgreSQL, Redis, the external Keycloak issuer, and the webhook signing secret. If the key set is reached over a private service address, configure the JWT JWK set URI separately while retaining the public issuer. |
| Worker | Share PostgreSQL with the API. Configure Kafka and the demo webhook receiver URL. Enable settlement and use the same signing secret as the receiver. |
| Keycloak | Use a persistent database and the production profile, with a public HTTPS hostname. Allow the exact `/dashboard` URL for sign-in, the root URL for post-logout redirection, and the site's HTTPS origin for web origins. Create demo credentials for the hosted realm. |
| PostgreSQL, Kafka, Redis | Keep data services on private networks. Use persistent storage for PostgreSQL and Kafka. Configure Redis credentials and TLS for a managed instance as applicable. |

Local Compose uses loopback-exposed infrastructure, a single Kafka broker, development Keycloak and local demo credentials. Keep these settings for local testing. For a hosted sandbox, provision private services and update the environment and reverse proxy for the chosen host.

## Release verification

1. Push to the GitHub repository and confirm that both CI jobs pass.
2. Deploy the dashboard, API, worker and infrastructure. Verify sign-in and fresh-session access over HTTPS.
3. Run the workflow using one sandbox payment. Confirm the same authorization and capture keys are safe to retry, Kafka settlement posts once, refund appears in the ledger, and webhook delivery is recorded.
4. Compare the hosted benchmark with the local baseline. Report the environment, configured load, observed HTTP requests/sec, captured payments/sec, p99 latency, error rate and dropped iterations. Kafka settlement throughput requires a separate measurement from capture.