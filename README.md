# RecordWatch

[![Java 17](https://img.shields.io/badge/Java-17-orange?logo=openjdk&logoColor=white)](https://openjdk.org/)
[![Spring Boot 3.5](https://img.shields.io/badge/Spring_Boot-3.5-6DB33F?logo=springboot&logoColor=white)](https://spring.io/projects/spring-boot)
[![PostgreSQL 16](https://img.shields.io/badge/PostgreSQL-16-4169E1?logo=postgresql&logoColor=white)](https://www.postgresql.org/)
[![Gradle 8.14.3](https://img.shields.io/badge/Gradle-8.14.3-02303A?logo=gradle&logoColor=white)](https://gradle.org/)
[![REST API](https://img.shields.io/badge/API-REST-0EA5E9)](#api-reference)
[![SEC EDGAR](https://img.shields.io/badge/Data-SEC_EDGAR-FF6B35)](#architecture-at-a-glance)

**RecordWatch is public-records middleware for SEC EDGAR filings.** It searches the SEC issuer directory, exposes recent filings through a REST API, and watches for new filings with reliable, retryable webhook alerts.

It is a compact, production-minded Java 17 and Spring Boot service built around PostgreSQL 16, Flyway, rate-limited SEC access, idempotent polling, and SSRF-safe webhook delivery.

## Contents

- [Why RecordWatch](#why-recordwatch)
- [Architecture at a glance](#architecture-at-a-glance)
- [Request flow](#request-flow)
- [Data model](#data-model)
- [Watch and alert pipeline](#watch-and-alert-pipeline)
- [Runtime topology](#runtime-topology)
- [Quick start](#quick-start)
- [API reference](#api-reference)
- [Verification](#verification)
- [Design notes](#design-notes)
- [Operating limits](#operating-limits)

## Why RecordWatch

| Capability | What it does |
|---|---|
| **Company discovery** | Loads the SEC ticker directory and ranks name/ticker searches with PostgreSQL `pg_trgm`. |
| **Recent filings** | Pulls `filings.recent` from SEC submissions, with form filtering and pagination. |
| **Watches** | Captures a filing baseline when a watch is created, so old filings do not trigger an alert flood. |
| **Idempotent polling** | Deduplicates filings by accession number and alerts by `(watch, accession)` under concurrent pollers. |
| **Reliable delivery** | Persists delivery state, claims due alerts with SQL leases, retries failed webhooks, and fences late worker results. |
| **Safer outbound calls** | Requires HTTPS on port 443, pins validated DNS answers, rejects private/reserved addresses, and disables redirects and automatic retries. |

## Architecture at a glance

```mermaid
flowchart TB
    subgraph Clients["Clients"]
        API["API clients / curl"]
        Receiver["Webhook receiver"]
    end

    subgraph RecordWatch["RecordWatch · Spring Boot 3.5"]
        REST["REST controllers<br/>companies · watches · actuator"]
        Catalog["CompanyCatalog"]
        Search["CompanyRepository<br/>pg_trgm search"]
        Watch["WatchService"]
        Poller["AlertPoller<br/>@Scheduled"]
        Delivery["AlertDeliveryWorker<br/>@Scheduled"]
        Gateway["EdgarGateway<br/>RestClient · token bucket · retries"]
        DB[("PostgreSQL 16<br/>Flyway schema")]
    end

    SEC["SEC EDGAR<br/>ticker directory + submissions"]
    Hook["Webhook endpoint<br/>HTTPS 443 · public IP"]

    API -->|"GET /companies · /filings"| REST
    API -->|"POST / GET / DELETE /watches"| REST
    REST --> Catalog
    REST --> Watch
    Catalog --> Search
    Catalog --> DB
    Search --> DB
    Watch --> Gateway
    Watch --> DB
    Poller --> DB
    Poller --> Gateway
    Gateway --> SEC
    Delivery --> DB
    Delivery --> Hook
    Receiver --- Hook

    classDef internal fill:#eef2ff,stroke:#6366f1,color:#312e81;
    classDef data fill:#dcfce7,stroke:#16a34a,color:#14532d;
    classDef external fill:#fff7ed,stroke:#f97316,color:#7c2d12;
    class REST,Catalog,Search,Watch,Poller,Delivery,Gateway internal;
    class DB data;
    class API,Receiver,SEC,Hook external;
```

**At a glance:** Spring MVC and Jakarta Bean Validation sit at the edge; the company catalog and repositories own PostgreSQL access; `EdgarGateway` owns all SEC HTTP concerns; `AlertPoller` and `AlertDeliveryWorker` run as scheduled background jobs. The only database tables are `company`, `filing`, `watch`, and `alert`, all created by Flyway.

## Request flow

```mermaid
sequenceDiagram
    autonumber
    actor Client
    participant API as CompanyController
    participant Catalog as CompanyCatalog
    participant Gateway as EdgarGateway
    participant DB as PostgreSQL
    participant SEC as SEC EDGAR

    Client->>API: GET /api/v1/companies?q=apple
    API->>Catalog: search("apple")
    Catalog->>DB: catalog exists?
    alt Catalog is empty
        Catalog->>Gateway: fetchCompanies()
        Gateway->>SEC: GET /files/company_tickers.json
        SEC-->>Gateway: ticker directory
        Gateway-->>Catalog: companies
        Catalog->>DB: upsert snapshot (transaction)
    end
    Catalog->>DB: trigram ranked search
    DB-->>Catalog: top 25 companies
    Catalog-->>Client: JSON companies

    Client->>API: GET /api/v1/companies/{cik}/filings?form=10-K&page=0
    API->>Catalog: requireCompany(cik)
    Catalog->>DB: lookup company
    API->>Gateway: fetchRecentFilings(cik)
    Gateway->>SEC: GET /submissions/CIK##########.json
    SEC-->>Gateway: filings.recent
    Gateway-->>API: filings
    API-->>Client: filtered page
```

The issuer directory is loaded on demand into an empty database and refreshed periodically. Existing issuer rows remain readable during an upstream outage. The filings endpoint reads the recent submissions snapshot directly from SEC EDGAR, normalizes the optional `form` filter, sorts newest first, and returns zero-based pages of up to 25 items.

## Data model

```mermaid
erDiagram
    COMPANY ||--o{ FILING : "has"
    COMPANY ||--o{ WATCH : "is watched"
    WATCH ||--o{ ALERT : "emits"
    FILING ||--o{ ALERT : "triggers"

    COMPANY {
        string cik PK
        string name
        string ticker
        string tickers
    }
    FILING {
        string accession_number PK
        string cik FK
        string form
        date filing_date
        string primary_document
    }
    WATCH {
        string id PK
        string cik FK
        string form
        string webhook_url
        string created_at
        string baseline_accessions
    }
    ALERT {
        string id PK
        string watch_id FK
        string accession_number FK
        string status
        int attempts
        string next_attempt_at
        string delivered_at
        string last_error
    }
```

- `company` stores the SEC issuer catalog, including all ticker aliases for a CIK.
- `filing` uses the SEC accession number as its primary key and is shared across watches.
- `watch` stores the optional singular `form` filter and the `baseline_accessions` snapshot captured at creation time.
- `alert` has a unique `(watch_id, accession_number)` key, plus persisted delivery status, attempt count, next attempt time, delivery timestamp, and last error.

## Watch and alert pipeline

1. **Create** — `POST /api/v1/watches` validates the request, checks the company exists, fetches the current recent-filings snapshot, and stores those accession numbers as the watch baseline.
2. **Poll** — `AlertPoller` checks each watched CIK every five minutes by default. The HTTP call happens outside a database transaction.
3. **Record** — For each matching new filing, the poller inserts the filing with `ON CONFLICT DO NOTHING` and creates an alert with `ON CONFLICT (watch_id, accession_number) DO NOTHING`. Duplicate polls and concurrent workers are harmless.
4. **Deliver** — `AlertDeliveryWorker` claims one due alert at a time using a SQL lease, sends the JSON event to the webhook URL, and records the result. An attempt number fences late results from an expired lease.
5. **Retry** — Failed deliveries become due again with exponential backoff: 30 seconds, then 60 seconds. The third failed attempt becomes terminal `FAILED`.

```mermaid
stateDiagram-v2
    [*] --> PENDING: new filing absent from baseline
    PENDING --> DELIVERING: claim with lease
    DELIVERING --> DELIVERED: HTTP 2xx
    DELIVERING --> PENDING: retryable failure (attempts < 3)
    DELIVERING --> FAILED: final failure or expired lease
    DELIVERED --> [*]
    FAILED --> [*]
    note right of DELIVERING
        attempt number fences
        late worker results
    end note
```

Each webhook request is a `POST` with `Content-Type: application/json` and `Idempotency-Key: <alertId>`:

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

### Webhook safety

Webhook destinations must use `https` on the default port `443`, cannot include credentials or a fragment, and must resolve only to public IP addresses. Redirects and automatic retries are disabled. DNS is revalidated for every attempt and pinned for the connection. Private, loopback, link-local, metadata, multicast, and reserved address ranges are rejected to reduce SSRF exposure.

## Runtime topology

```mermaid
flowchart LR
    subgraph Compose["Docker Compose"]
        direction LR
        APP["app<br/>Java 17 · Spring Boot 3.5<br/>:8080"]
        DB["db<br/>PostgreSQL 16<br/>:5432"]
    end

    Client["curl / browser"] -->|"HTTP :8080"| APP
    APP -->|"JDBC"| DB
    APP -->|"HTTPS"| EDGAR["SEC EDGAR"]
    APP -->|"HTTPS webhook"| Hook["Receiver"]

    classDef app fill:#e0f2fe,stroke:#0284c7,color:#0c4a6e;
    classDef db fill:#dcfce7,stroke:#16a34a,color:#14532d;
    classDef ext fill:#fff7ed,stroke:#f97316,color:#7c2d12;
    class APP app;
    class DB db;
    class Client,EDGAR,Hook ext;
```

The development database binds to loopback port `5432`; the application binds to port `8080`. The Compose database password is a local default and can be overridden with `DATABASE_PASSWORD` before starting a new Compose volume.

## Quick start

### Prerequisites

- Java **17**
- Docker Engine with Docker Compose
- A descriptive SEC `User-Agent` containing an email address you monitor

### Run with the Gradle Wrapper

```bash
export SEC_USER_AGENT='RecordWatch you@example.org'
docker compose up -d --wait db
./gradlew bootRun
```

### Run the app and database in containers

```bash
export SEC_USER_AGENT='RecordWatch you@example.org'
docker compose --profile app up --build -d
```

The app is available at `http://localhost:8080`. The SEC email above is a placeholder; replace it with your own contact address.

## API reference

| Method | Path | Description |
|---|---|---|
| `GET` | `/api/v1/companies?q={query}` | Search company names and ticker symbols; exact ticker matches rank first, up to 25 results. |
| `GET` | `/api/v1/companies/{cik}` | Fetch one company by padded or unpadded CIK. |
| `GET` | `/api/v1/companies/{cik}/filings?form={form}&page={page}` | List recent filings; optional single form filter, zero-based page, 25 per page. |
| `POST` | `/api/v1/watches` | Create a watch and capture its filing baseline. Returns `201 Created` with an `id`. |
| `GET` | `/api/v1/watches/{id}/alerts` | List alerts for a watch, newest first. |
| `DELETE` | `/api/v1/watches/{id}` | Delete a watch and cascade its alerts; returns `204 No Content`. |
| `GET` | `/actuator/health` | Service health endpoint. |

All API errors use RFC 7807 problem responses. Request bodies are validated with Jakarta Bean Validation, and unsupported watch request fields — including `formTypes` — are rejected with HTTP `400`. The watch API uses a **single optional `form` field**, not `formTypes[]`. The external SEC EDGAR parser remains tolerant of unknown fields.

```bash
base=http://localhost:8080

curl -fsS "$base/actuator/health"
curl -fsS -G "$base/api/v1/companies" --data-urlencode 'q=apple'
curl -fsS "$base/api/v1/companies/320193"
curl -fsS -G "$base/api/v1/companies/320193/filings" \
  --data-urlencode 'form=10-K' --data-urlencode 'page=0'
```

### Create and inspect a watch

```bash
# Replace with an HTTPS receiver you control on port 443 resolving to a public IP.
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

## Verification

```bash
./gradlew clean build
```

Gradle generates:

- Test reports: `build/reports/tests/test/index.html`
- JaCoCo HTML and XML reports: `build/reports/jacoco/test/`

The suite uses JUnit 5, Mockito, WireMock, and PostgreSQL 16 via Testcontainers. The Testcontainers scenario skips when Docker is unavailable.

An existing **disposable test** PostgreSQL 16 database can run the same scenario without Docker:

```bash
RECORDWATCH_TEST_JDBC_URL=jdbc:postgresql://localhost:5432/recordwatch_test \
RECORDWATCH_TEST_DATABASE_USER=recordwatch \
RECORDWATCH_TEST_DATABASE_PASSWORD=recordwatch \
./gradlew test --tests '*RecordWatchStandalonePostgresTest'
```

The database-backed alert persistence suite can be run against a disposable PostgreSQL 16 database:

```bash
RECORDWATCH_ALERTS_TEST_DATABASE_URL=jdbc:postgresql://localhost:5432/recordwatch_test \
RECORDWATCH_ALERTS_TEST_DATABASE_USER=recordwatch \
RECORDWATCH_ALERTS_TEST_DATABASE_PASSWORD=recordwatch \
./gradlew test --tests '*AlertPersistenceTest'
```

The alert persistence test defaults to user `recordwatch` with an empty password when the user and password variables are omitted.

GitHub Actions validates the wrapper, checks Docker, runs the build with all eight `AlertPersistenceTest` cases against PostgreSQL 16, requires the PostgreSQL Testcontainers scenarios to execute without skipping, and runs a Docker Compose smoke test that builds the app, checks `/actuator/health`, and removes the containers. Test and coverage reports are uploaded as workflow artifacts.

## Design notes

- **Controllers and problem responses** — Spring MVC controllers validate input with Jakarta annotations and return JSON. Spring maps HTTP failures to RFC 7807 problem details, similar to an exception handler registered on a FastAPI app.
- **Constructor injection and interfaces** — Spring discovers `@Service` and repository beans and resolves their constructor arguments. Controllers and scheduled jobs depend on `EdgarGateway`, comparable to a typed protocol supplied by a FastAPI dependency provider and replaced in tests.
- **Persistence boundaries** — Flyway owns the schema. Spring Data JPA handles standard company repository operations, while a handwritten SQL query uses PostgreSQL `pg_trgm` indexes for ranked company search. A JDBC batch upsert persists the SEC ticker catalog and groups ticker aliases by CIK.
- **Short transactions** — The catalog writer's `@Transactional` method wraps the batch write, similar to a SQLAlchemy session transaction. The SEC fetch happens before the database write so the transaction stays short.
- **Idempotent polling** — `AlertPoller` holds no database transaction while calling EDGAR. Each snapshot is written through a separate `@Transactional` repository method. Row-level `FOR KEY SHARE` locks protect watch deletion, while unique constraints and `ON CONFLICT DO NOTHING` make repeated or concurrent polls idempotent.
- **Leased delivery** — Alert delivery uses a SQL lease (`status = 'DELIVERING'` plus `next_attempt_at`) instead of holding a transaction open during a network call. The attempt number fences late responses, and the `alert` row keeps delivery history visible through the alerts endpoint.
- **Tolerant external parsing, strict API input** — SEC EDGAR payloads use an isolated, tolerant parser for unknown fields. Web request bodies are strict and reject unknown fields such as `formTypes`.

## Project layout

```text
src/main/java/dev/johaan/recordwatch/
├── api/        RFC 7807 error handling and input helpers
├── company/    Company catalog, JPA repository, search, controller
├── edgar/      SEC EDGAR gateway, token bucket, retry/parsing
└── alerts/     Watches, polling, alert store, webhook delivery
src/main/resources/
├── application.yml
└── db/migration/   Flyway migrations
src/test/java/dev/johaan/recordwatch/
├── alerts/      Persistence, controller, service, SSRF tests
├── company/     Company controller tests
├── edgar/       WireMock gateway, properties, token-bucket tests
└── integration/ PostgreSQL HTTP and Testcontainers scenarios
```

## Operating limits

- The discovery catalog covers issuers in the SEC ticker directory. The filings endpoint and poller use `filings.recent`. Older archive segments and catch-up after an outage longer than the recent window are outside the MVP.
- Each application process paces SEC calls at eight requests per second by default. Instances behind the same IP share the SEC rate allowance, so run a single instance with the default settings. The gateway bounds each response body to 8 MiB and retries HTTP 429 and 5xx within its configured attempt and backoff limits.
- The watch API has no account or authorization layer. Run it on a trusted network or put it behind an authenticated proxy.
- Webhooks must use HTTPS on port 443 and resolve only to public IP addresses; private destinations are rejected by design.
