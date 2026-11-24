# Jenkins setup for TrackwayPay

The root `Jenkinsfile` checks out the repository, runs the backend integration tests against PostgreSQL and Redis, builds the app containers, and runs the full Compose smoke test. The smoke test exercises Keycloak login, merchant isolation, retries, Kafka settlement, refunds, ledger entries and signed webhook receipts.

## Controller and agent

1. Use a Jenkins controller with the **Pipeline**, **Git** and **JUnit** plugins.
2. Configure a Linux build agent labelled `trackwaypay-docker` with **one executor**. Install Java 21, Maven 3.9+, Node.js 24, Git, Docker Engine and Docker Compose v2. The Jenkins agent user must be able to run `docker compose`.
3. Keep the controller and unrelated Docker workloads off the test agent. The smoke test uses fixed localhost ports `5173`, `5432`, `6379`, `8081` and `9092`. Jenkins uses the `trackwaypay-jenkins` Compose project and removes that project's test volumes after each run.

## Connect the private repository

1. In Jenkins, create a **Pipeline** job and choose **Pipeline script from SCM → Git**.
2. Set Repository URL to `https://github.com/sakkutify/trackwaypay.git` and select a Jenkins credential with read access to this private repository. For HTTPS, use a repository-scoped GitHub token with Contents read permission. Store it as a Jenkins username/password credential.
3. Set branch to `*/main` and Script Path to `Jenkinsfile`.
4. Run **Build Now**. Configure SCM polling or a GitHub webhook if you want pushes to start builds automatically. Verify that the job displays the JUnit report and that the smoke stage passes.

This pipeline verifies the app and builds container images on the agent. A deployment stage will require the hosting target and its Jenkins credentials.