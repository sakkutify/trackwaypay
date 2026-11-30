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

The app images run the checked-in Gradle wrapper on Java 21. `Dockerfile.cloud` also bundles the
production React dashboard. The existing Keycloak service is deployed independently.

Push the release revision to `release-gradle`. The push runs **TrackwayPay CI**, which exercises the
backend against PostgreSQL and Redis and runs the full Docker Compose smoke test. The Gradle wrapper
can also run the backend integration tests from a shell with the test database and Redis configured:

```text
./gradlew --no-daemon clean check bootJar
```

Keep the Render service's automatic deployments off. Set `RENDER_API_KEY` in your release shell
and authenticate GitHub CLI. Set `$serviceId` and `$sourceId` to the app service and its linked Docker
Build Source. After CI passes, use the release script to build the tested revision and promote its
returned build ID:

```powershell
$release = ./scripts/render-release.ps1 -Action Build -ServiceId $serviceId -BuildSourceId $sourceId -Revision (git rev-parse HEAD)
./scripts/render-release.ps1 -Action Deploy -ServiceId $serviceId -BuildSourceId $sourceId -BuildId $release.buildId
```

After deployment, verify public health, merchant sign-in and a test payment link. Record the build ID
and deploy ID together once those checks pass. To restore that release later, use its successful
deploy ID. Render restores the original artifact, including the build ID for Build Source deployments.

```powershell
./scripts/render-release.ps1 -Action Rollback -ServiceId $serviceId -DeployId $stableDeployId
```

Keep database migrations compatible with the previous release. Although the app artifact rolls back,
the managed PostgreSQL database keeps its current data and migrations.

[Render build and promotion API](https://api-docs.render.com/reference/create-deploy) ·
[Render artifact rollbacks](https://render.com/docs/rollbacks)
