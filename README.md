# RecordWatch

RecordWatch is a Java 17 and Spring Boot service for looking up SEC EDGAR issuers, browsing recent filings, and receiving webhook alerts for new filings. PostgreSQL persists the company catalog, filings discovered by the poller, watches, and delivery state.

## Run locally

Install Java 17, Docker Engine, and Docker Compose. Set a descriptive SEC User-Agent with an email address you monitor. The address below is a placeholder.

```bash
export SEC_USER_AGENT='RecordWatch you@example.org'
docker compose up -d --wait db
./gradlew bootRun
```

To run the app and database together, use the same environment variable and run `docker compose --profile app up --build -d`. The app binds to port 8080 and the development database binds to loopback port 5432. The Compose database password is a local default. Override it with `DATABASE_PASSWORD` before starting a new Compose database volume.

## Try the API

```bash
base=http://localhost:8080
curl -fsS "$base/actuator/health"
curl -fsS -G "$base/api/v1/companies" --data-urlencode 'q=apple'
curl -fsS "$base/api/v1/companies/320193"
curl -fsS -G "$base/api/v1/companies/320193/filings" \
  --data-urlencode 'form=10-K' --data-urlencode 'page=0'
```

The search accepts company names and ticker symbols, ranks exact ticker matches first, and returns up to 25 results. Both padded and unpadded CIKs are accepted. Filing pages are zero-based and contain up to 25 recent results. The optional form filter matches one form code, including its amendment suffix when present.

```bash
# Replace with an HTTPS receiver you control.
webhook_url=https://your-receiver.example.org/recordwatch
watch_json=$(curl -fsS "$base/api/v1/watches" \
  -H 'Content-Type: application/json' \
  --data "{\"cik\":\"320193\",\"form\":\"10-K\",\"webhookUrl\":\"$webhook_url\"}")
printf '%s\n' "$watch_json"
watch_id=$(printf '%s' "$watch_json" | python3 -c 'import json,sys; print(json.load(sys.stdin)["id"])')
curl -fsS "$base/api/v1/watches/$watch_id/alerts"
curl -fsS -X DELETE "$base/api/v1/watches/$watch_id"
```

Omit `form` to subscribe to all forms for the issuer. A new watch has no alerts until a later snapshot includes a matching filing absent from its baseline. The automated PostgreSQL scenarios use controlled snapshots to demonstrate this transition without waiting for a live filing.

The watch API uses a single optional `form` field, not `formTypes[]`. Unsupported request fields, including `formTypes`, are rejected with HTTP `400` and an RFC 7807 problem response. The external SEC EDGAR parser remains tolerant of unknown fields.

## Watches and alert delivery

A `POST /api/v1/watches` request returns `201 Created` with an `id`. The watch records the issuer's recent accession numbers as its baseline, so historical filings do not create a flood of alerts. The response to `GET /api/v1/watches/{id}/alerts` is a JSON array ordered newest first. `DELETE /api/v1/watches/{id}` returns `204 No Content` and cascades to that watch's alerts.

The scheduled poller checks watched issuers every five minutes by default (`recordwatch.alerts.poll-delay`, ISO-8601 duration) and records new filings and alerts in one database transaction per issuer. A separate delivery worker runs every five seconds (`recordwatch.alerts.delivery-delay`). Both schedules can be disabled for integration tests with `recordwatch.alerts.enabled=false`.

Each due alert is claimed with a database lease and delivered as an HTTPS `POST` containing:

```json
{
  "alertId": "5eb7d0b0-4c1a-4c84-b9a4-0f1a4f6e8c62",
  "watchId": "4b0a4a4c-9a0c-4ba1-8b72-0a1f7d4e9c31",
  "cik": "0000320193",
  "accessionNumber": "0000320193-26-000010",
  "form": "10-K",
  "filingDate": "2026-11-05",
  "primaryDocument": "current.htm"
}
```

The request sends `Idempotency-Key: <alertId>`. Delivery status, attempts, next attempt time, delivery timestamp, and a bounded error summary are persisted in `alert`. Failed deliveries are retried up to three attempts with exponential backoff (30 seconds, then 60 seconds; the third failure becomes terminal `FAILED`). A worker that loses its lease cannot overwrite a newer attempt's result.

Webhook destinations must use `https` on the default port `443`, cannot include credentials or a fragment, and must resolve only to public IP addresses. Redirects and automatic retries are disabled, DNS is revalidated for every attempt and pinned for the connection, and private, loopback, link-local, metadata, multicast, and reserved address ranges are rejected to reduce SSRF exposure.

For focused local testing of the database-backed alert suite against a disposable PostgreSQL 16 database:

```bash
RECORDWATCH_ALERTS_TEST_DATABASE_URL=jdbc:postgresql://localhost:5432/recordwatch_test \
RECORDWATCH_ALERTS_TEST_DATABASE_USER=recordwatch \
RECORDWATCH_ALERTS_TEST_DATABASE_PASSWORD=recordwatch \
./gradlew test --tests '*AlertPersistenceTest'
```

The alert persistence test defaults to user `recordwatch` with an empty password when the user and password variables are omitted.

## Architecture

- Spring MVC controllers validate input with Jakarta annotations and return JSON. Spring maps HTTP failures to RFC 7807 problem details, similar to an exception handler registered on a FastAPI app.
- Spring discovers `@Service` and repository beans and resolves their constructor arguments. Controllers and scheduled jobs depend on the `EdgarGateway` interface. In Python, the comparable boundary is a typed protocol supplied by a dependency provider and replaced in tests.
- Flyway owns the schema. Spring Data JPA generates the standard company repository operations. The search uses a handwritten SQL query over PostgreSQL `pg_trgm` indexes. A JDBC batch upsert persists the SEC ticker catalog and groups ticker aliases by CIK.
- Spring wraps the catalog writer's `@Transactional` method with a transaction boundary. Think of a SQLAlchemy session transaction scoped to the batch operation. The gateway fetch happens before the database write so the database transaction stays short.
- The SEC issuer directory is loaded on demand into an empty database and refreshed periodically. Existing issuer rows stay readable during an upstream outage. The filings API reads the recent submissions snapshot directly from SEC EDGAR.
- `@Scheduled` methods act like a cron worker in a Python service. The poller holds no database transaction while calling EDGAR; each snapshot is then written through a separate `@Transactional` repository method. Row-level `FOR KEY SHARE` locks protect watch deletion, while unique constraints and `ON CONFLICT DO NOTHING` make repeated or concurrent polls idempotent.
- Alert delivery uses a SQL lease (`status = 'DELIVERING'` plus `next_attempt_at`) instead of holding a transaction open during a network call. The attempt number fences late responses, and the `alert` row keeps delivery history visible through the alerts endpoint.

## Verify

```bash
./gradlew clean build
```

Gradle generates the test report at `build/reports/tests/test/index.html` and JaCoCo HTML and XML reports under `build/reports/jacoco/test/`. The suite uses JUnit 5, Mockito, WireMock, and PostgreSQL 16 via Testcontainers. The Testcontainers scenario skips when Docker is unavailable.

An existing **disposable test** PostgreSQL 16 database can run the same scenario without Docker.

```bash
RECORDWATCH_TEST_JDBC_URL=jdbc:postgresql://localhost:5432/recordwatch_test \
RECORDWATCH_TEST_DATABASE_USER=recordwatch \
RECORDWATCH_TEST_DATABASE_PASSWORD=recordwatch \
./gradlew test --tests '*RecordWatchStandalonePostgresTest'
```

GitHub Actions validates the wrapper, checks for Docker, runs the build with all eight `AlertPersistenceTest` cases against PostgreSQL 16, requires the PostgreSQL Testcontainers scenarios to execute, and runs a Docker Compose smoke test that builds the app, checks `/actuator/health`, and removes the containers. The workflow uploads the test and coverage reports.

## Operating limits

- The discovery catalog covers issuers in the SEC ticker directory. The filings endpoint and poller use `filings.recent`. Older archive segments and catch-up after an outage longer than the recent window are outside the MVP.
- Each application process paces SEC calls at eight requests per second by default. Instances behind the same IP share the SEC rate allowance, so run a single instance with the default settings. The gateway bounds each response body to 8 MiB and retries HTTP 429 and 5xx within its configured attempt and backoff limits.
- The watch API has no account or authorization layer. Run it on a trusted network or put it behind an authenticated proxy.
