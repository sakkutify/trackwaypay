# Cloud sandbox on Northflank and Aiven

This deployment uses two Northflank services. The first serves the React site and Spring Boot API and runs the existing Kafka settlement and webhook consumers in the same JVM. The second runs Keycloak. Local Compose and the separate-worker Linux deployment use their existing topology.

Northflank documents a [Sandbox with two services and no card](https://northflank.com/pricing). Before creating services, check that the project offers an eligible 512 MiB app instance and an eligible 1 GiB Keycloak instance within the free allowance. [Keycloak's container guide](https://www.keycloak.org/server/containers#_specifying_different_memory_settings) gives approximately 750 MiB as a baseline to match its previous heap defaults.

[Aiven Free](https://aiven.io/free-tier) provides one Kafka, one PostgreSQL, and one Valkey service per account. Use Free for all three. These services have capped resources and can be paused after extended inactivity.

## Data services

1. Create the Aiven PostgreSQL Free service and create separate `trackwaypay` and `keycloak` databases with separate database users. Grant each user ownership or migration rights on its respective database.
2. Create the Aiven Kafka Free service. Add the topic `trackwaypay.payment-captured.v1` with up to two partitions and a replication factor supported by the cluster. Enable SASL over TLS. The hosted application uses an existing topic and leaves broker topic creation disabled.
3. Create an Aiven Valkey Free service and use its TLS connection URL for Redis-compatible rate limiting.
4. Mount the PostgreSQL CA certificate on both Northflank services at `/etc/trackwaypay/postgres-ca.pem`. Use this certificate from the JDBC URL with `sslmode=verify-full`. Set the Kafka CA separately in the app environment as PEM.

## Northflank services

Create the combined services from the deployment branch of `sakkutify/trackwaypay`. Each exposes a public HTTPS port backed by container port `8080`. Use the generated HTTPS origins to configure both services.

| Service | Dockerfile | Build context | Health check |
|---|---|---|---|
| `trackwaypay-app` | `/Dockerfile.cloud` | `/` | `GET /healthz` |
| `trackwaypay-auth` | `/infra/hosted/Dockerfile` | `/infra/hosted` | TCP on port `8080` |

Set the app build argument `VITE_KEYCLOAK_URL` to the auth HTTPS origin. The origin needs no trailing slash. This value is public and included in the React build.

| App runtime variable | Value |
|---|---|
| `TRACKWAYPAY_DB_URL` | JDBC URL for the app database, including `sslmode=verify-full&sslrootcert=/etc/trackwaypay/postgres-ca.pem` |
| `TRACKWAYPAY_DB_USER`, `TRACKWAYPAY_DB_PASSWORD` | App database credentials |
| `TRACKWAYPAY_KAFKA_BOOTSTRAP` | Aiven SASL endpoint in `host:port` form |
| `TRACKWAYPAY_KAFKA_JAAS` | Client JAAS configuration with SASL username and password |
| `TRACKWAYPAY_KAFKA_CA` | Kafka broker CA in PEM format |
| `TRACKWAYPAY_KAFKA_SASL_MECHANISM` | Match the configured broker mechanism. Defaults to `SCRAM-SHA-256`. |
| `TRACKWAYPAY_REDIS_URL` | Valkey `rediss://` URL |
| `TRACKWAYPAY_OIDC_ISSUER` | Auth HTTPS origin followed by `/realms/trackwaypay` |
| `TRACKWAYPAY_WEBHOOKS_SECRET` | Random signing secret shared by the in-process sender and receiver |

The JAAS format for SCRAM is `org.apache.kafka.common.security.scram.ScramLoginModule required username="USERNAME" password="PASSWORD";`. Store provider secrets in the service runtime environment.

| Auth runtime variable | Value |
|---|---|
| `KC_HOSTNAME` | Auth HTTPS origin |
| `KC_DB_URL` | JDBC URL for the Keycloak database, with the same CA verification flags |
| `KC_DB_USERNAME`, `KC_DB_PASSWORD` | Keycloak database credentials |
| `TRACKWAYPAY_PUBLIC_ORIGIN` | App HTTPS origin, without a trailing slash |
| `TRACKWAYPAY_MERCHANT_PASSWORD` | Random initial password for the sandbox merchant |

Start Keycloak with both origins configured before serving the React application. The hosted realm creates `demo-merchant` on its first import. Apply a public port path policy for the auth service allowing `/realms/trackwaypay/*` and `/resources/*`, with admin and master realm routes kept private. Refer to the [Keycloak reverse proxy recommendations](https://www.keycloak.org/server/reverseproxy#_exposed_path_recommendations).

## Render Free alternative

The same Dockerfiles can be built as Render Docker web services from the deployment branch. Use the free plan on both services and review its [runtime and usage limits](https://render.com/docs/free). The app honors Render's `PORT` environment variable. Set auth service `PORT=8080` to match Keycloak's listener. Put the app and auth service in the same region.

When using Render Free Key Value, place it in the same region as the app. Set `TRACKWAYPAY_REDIS_URL` to its internal Redis URL and leave public access disabled. Aiven Valkey is only needed if Render Key Value is not used.

Render mounts secret files under `/etc/secrets`. If the PostgreSQL CA is uploaded as `postgres-ca.pem`, use `sslrootcert=/etc/secrets/postgres-ca.pem` in both JDBC URLs. Configure the exact public app and auth origins from Render before testing sign-in.

The Keycloak image defaults to a heap ceiling for a 1 GiB target. For a Free Render instance with 512 MiB, test a smaller `JAVA_OPTS_KC_HEAP` such as `-Xms64m -Xmx176m` and confirm cold startup and login under the instance memory cap. Budget for cold starts on both web services. Settlement and webhook processing run while the app instance is awake.

## Verify

1. Open the public landing page and `/dashboard` in a fresh browser session.
2. Confirm that an unauthenticated request to `/api/payments` is rejected and that the redirect URI uses the public app origin and `/dashboard`.
3. Sign in as the demo merchant, authorize a sandbox payment and capture it. Confirm the state moves to settled and the ledger and signed webhook receipt update.
4. Retry capture with the original idempotency key and confirm the same result.

## Razorpay Test Mode orders

The merchant dashboard includes Payment Links. The default deployment uses Razorpay-hosted Test Mode links.
The existing sandbox Payments, Settlements and Ledger views continue to use the simulator.

Set all three variables on the app service to enable Razorpay Test Mode:

| Variable | Value |
| --- | --- |
| TRACKWAYPAY_RAZORPAY_TEST_KEY_ID | Razorpay Test API key ID beginning with rzp_test_ |
| TRACKWAYPAY_RAZORPAY_TEST_KEY_SECRET | The matching Test API key secret |
| TRACKWAYPAY_RAZORPAY_TEST_WEBHOOK_SECRET | An independent random secret of at least 32 characters |

Test Mode accepts only Test Mode credentials. When all three variables are unset, existing orders remain
readable and provider actions are disabled.

In the Razorpay Payments dashboard, switch to Test Mode and add a webhook for the public app origin followed
by /api/razorpay/test-webhook. Use the same webhook secret configured on the app service. Subscribe to
payment_link.paid, payment_link.expired, payment_link.cancelled, payment.failed, refund.created,
refund.processed and refund.failed. Use the Test Mode webhook configuration for this URL.

For release verification, create a test order, check that the link opens Razorpay in Test Mode, and complete a
mock payment. Check the status, receipt and ledger. Exercise a failed attempt, replay a webhook delivery,
verify status reconciliation, and request a full test refund. If Razorpay rejects the refund, check that the
separate Simulate refund action records a demo ledger entry and identifies it as simulated. The settlement action is an explicitly labeled
simulation. It does not initiate any bank movement.

[Razorpay payment-link events](https://razorpay.com/docs/webhooks/payment-links) ·
[Razorpay webhook validation](https://razorpay.com/docs/webhooks/validate-test)

## Share a payment link on WhatsApp

In **Payment Links**, enter the order reference, amount and the consenting customer's international mobile
number. The customer name is optional. After Razorpay creates the link, click **Open WhatsApp** and press
**Send** in WhatsApp. The draft contains the order reference, amount and Razorpay payment link.
It uses the same wording in Test Mode and Live Mode.

In Test Mode, confirm for each share that the recipient knows they are testing and has agreed to receive
the link. For deployments that also require a fixed list, configure `TRACKWAYPAY_WHATSAPP_TEST_RECIPIENTS`
on the app service as a comma-separated list of E.164 numbers. The regular WhatsApp app or WhatsApp Web
handles the message. The order stores no phone number or name from the sharing form.

[WhatsApp Click to Chat help](https://faq.whatsapp.com/5913398998672934/?locale=en_US)

## Razorpay Live Mode

Use a separate app installation with private merchant authentication.
Set `TRACKWAYPAY_RAZORPAY_MODE=LIVE`, `TRACKWAYPAY_RAZORPAY_LIVE_KEY_ID` (beginning with `rzp_live_`),
`TRACKWAYPAY_RAZORPAY_LIVE_KEY_SECRET`, `TRACKWAYPAY_RAZORPAY_LIVE_WEBHOOK_SECRET` (at least 32 characters)
and `TRACKWAYPAY_RAZORPAY_LIVE_MERCHANTS` (comma-separated merchant UUIDs from the trusted JWT claim).
Register Razorpay's Live Mode webhook at `/api/razorpay/live-webhook` for the events listed above.
Payment links are scoped by environment. Only the listed merchants can
access Live Mode payment links. Live payment links support provider refunds and exclude test simulations.
The other dashboard tabs still show the existing TrackwayPay simulator.

## Partial refunds and settlement reconciliation

For a captured payment link, open the order and choose **Refund a custom amount**. Each request has
its own idempotency key and reserves the requested amount until Razorpay confirms or definitively
rejects it. An unconfirmed submission can be retried from the same order. Signed webhooks and
**Refresh provider status** update the pending operation. The ledger posts the amount once on
confirmation. A rejected Test Mode request also offers an explicitly labeled sandbox simulation.

In **Settlement reconciliation**, select Razorpay or the TrackwayPay simulator and choose the UTC report
window. Paste a normalized CSV with the header below. Amounts are positive integer paise. Use the
gross payment or refund amount before settlement fees. Use Razorpay payment/refund IDs for Razorpay
and the payment UUID for the simulator.

```csv
kind,reference,amount_paise
PAYMENT,pay_example123,100000
REFUND,rfnd_example123,30000
```

The comparison lists exact matches, amount differences, items missing from either side and recently
booked items still within a two-day settlement window. It reads the merchant's ledger and excludes
simulated Razorpay refunds from provider matching. The simulator is a second sandbox source.
This comparison uses manually supplied reports. An external gateway can be added by integrating its
payment records and mapping its settlement exports into the same report format.

## Public demo signup and Cashfree Sandbox

The sandbox dashboard can display a **Create demo account** button. It uses Keycloak self-registration,
and the payment APIs use the new account's authenticated subject as the merchant identity. The shared
demo link quota applies to Test Mode link creation, including when signup is disabled.

When the hosted realm has a Google provider with alias `google`, set
`TRACKWAYPAY_GOOGLE_DEMO_SIGNUP=true` on the Test Mode app service. The dashboard then shows
**Create account** and opens the Google sign-in flow when the merchant selects it. On first sign-in, Keycloak
creates the account through its first broker login flow. The email/password registration toggle
remains separate.

For the existing hosted realm, configure SMTP and send a Keycloak test email. In **Realm settings →
Login**, enable **User registration**, **Verify email** and **Forgot password**. Confirm any existing
demo-user email is verified before enabling realm-wide verification. Set
`TRACKWAYPAY_PUBLIC_DEMO_SIGNUP=true` on the Test Mode app service to show the dashboard button.
Existing Keycloak realm imports are skipped, so apply these settings to the running realm deliberately
after the release review. To close hosted signup, disable registration in Keycloak and set the app
flag to false.

Local Compose supplies the same signup flag to Keycloak and the app. Signup defaults to enabled
on the loopback-only stack. Set `TRACKWAYPAY_PUBLIC_DEMO_SIGNUP=false` before starting it to use only
the preconfigured accounts. Recreate the local Keycloak container when changing this flag, so it
imports the setting into the new disposable realm.

Set these variables on the app service to enable Cashfree on Test Mode only:

| Variable | Value |
| --- | --- |
| `TRACKWAYPAY_CASHFREE_SANDBOX_CLIENT_ID` | Cashfree Sandbox Client ID |
| `TRACKWAYPAY_CASHFREE_SANDBOX_CLIENT_SECRET` | Cashfree Sandbox Client Secret |
| `TRACKWAYPAY_CASHFREE_SANDBOX_WEBHOOK_URL` | Public HTTPS app URL followed by `/api/cashfree/test-webhook` |

Register the Cashfree payment-link and refund notifications against the sandbox endpoint. New orders
store their selected gateway. The sandbox link uses provider test customer details with notifications
disabled. In reconciliation, use **Cashfree Sandbox** with the same normalized CSV columns as Razorpay.
Use the Cashfree `cf_payment_id` and `cf_refund_id` as references. Sample settlement lines represent
fixture data when the sandbox does not supply an export.

Release verification includes registering a new demo account, checking merchant isolation with the
existing account, completing a Cashfree test checkout, and exercising a partial refund and report
comparison. Keep Cashfree disabled if the hosted sandbox smoke test has not passed.

[Keycloak signup](https://www.keycloak.org/docs/latest/server_admin/index.html#_user-registration) ·
[Cashfree links](https://www.cashfree.com/docs/api-reference/payments/latest/payment-links/create-payment-link) ·
[Cashfree refunds](https://www.cashfree.com/docs/api-reference/payments/latest/refunds/create-refund)
