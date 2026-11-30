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

## Deploy on an existing Linux Docker host

The hosted Compose overlay assumes one Linux host, a recent Docker Compose supporting `!override` (2.24.4 or later), and two DNS names pointing to the host. The dashboard uses one name and Keycloak the other. Caddy binds ports 80 and 443 and provisions HTTPS. Confirm the ports are available if the host already has a proxy.

Copy [the environment example](../infra/hosted/deploy.env.example) to a private file outside the checkout, such as `/etc/trackwaypay/hosted.env`, and restrict it to the deploy user. Set both hostnames and generate separate random values for the application database, Keycloak database, webhook signing secret, and sandbox merchant password. The optional bootstrap administrator is for private Keycloak administration from the host.

Run from the release checkout. Use the same project name and environment file for updates so the hosted volumes are reused.

```sh
docker compose --env-file /etc/trackwaypay/hosted.env \
  -p trackwaypay-hosted -f compose.yaml -f compose.hosted.yaml --profile app config --quiet
docker compose --env-file /etc/trackwaypay/hosted.env \
  -p trackwaypay-hosted -f compose.yaml -f compose.hosted.yaml --profile app up -d --build --wait
```

The overlay publishes only Caddy. Keycloak uses a separate persistent PostgreSQL database and imports the hosted realm with exact dashboard callback URLs. The API fetches signing keys from the public HTTPS auth URL, so that hostname must also be reachable from the containers. The realm seeds `demo-merchant` on first startup. Change an existing merchant's password through Keycloak administration. The startup realm import leaves existing realm data in place.

Run the read-only HTTPS smoke check after DNS and certificates are ready.

```sh
node scripts/check-hosted.mjs https://pay.example.com https://auth.example.com
```

Complete the [release verification](#release-verification) with the hosted demo merchant. Keep the external env file and project volumes when releasing a new version. Jenkins can invoke the same Compose commands from a separate deploy job once its agent has access to the release checkout and host. The test job uses a separate Compose project and cleans up its test volumes.

## Release verification

1. Push to the GitHub repository and confirm that both CI jobs pass.
2. Deploy the dashboard, API, worker and infrastructure. Verify sign-in and fresh-session access over HTTPS.
3. Run the workflow using one sandbox payment. Confirm the same authorization and capture keys are safe to retry, Kafka settlement posts once, refund appears in the ledger, and webhook delivery is recorded.
4. Compare the hosted benchmark with the local baseline. Report the environment, configured load, observed HTTP requests/sec, captured payments/sec, p99 latency, error rate and dropped iterations. Kafka settlement throughput requires a separate measurement from capture.
## Gradle build releases on Render

Both application images build with the checked-in Gradle wrapper and Java 21. The cloud image also
bundles the production React dashboard. The Keycloak service has its own deployment.

Keep Render automatic deploys off. GitHub pushes run **TrackwayPay CI**, which exercises the backend
against PostgreSQL and Redis and performs the full Docker Compose functional test. For the same
backend checks from a shell, start a test database and Redis, configure the connection variables,
and run:

```text
./gradlew --no-daemon clean check bootJar
```

Merge approved feature PRs into the Render service's integration branch
(`codex/trackwaypay-cloud` for the sandbox). Each merge runs CI. When ready to ship the accumulated
features, set `RENDER_API_KEY` in the release shell, authenticate GitHub CLI, and set `$serviceId` to the
Render app service ID. The release command snapshots the integration branch's current commit, verifies
its backend and Compose push checks, then asks Render to build and deploy that exact commit:

```powershell
$release = ./scripts/render-release.ps1 -Action Deploy -ServiceId $serviceId
```

To select an earlier release cutoff, add `-Revision <full-commit-sha>`. That commit must already be in
the integration branch and have passing push checks on that branch.

The current Render workspace creates the build as part of that explicit deploy. Record the returned
deploy ID after public health, merchant sign-in and test payment smoke checks pass. Render keeps the
artifact for recent successful deploys. Roll back to a known stable deploy ID to reuse its artifact:

```powershell
./scripts/render-release.ps1 -Action Rollback -ServiceId $serviceId -DeployId $stableDeployId
```

The managed PostgreSQL database keeps its current data and migrations across application rollbacks.
Keep migrations compatible with the preceding application artifact.

[Render deploy API](https://api-docs.render.com/reference/create-deploy) ·
[Render artifact rollbacks](https://render.com/docs/rollbacks)
