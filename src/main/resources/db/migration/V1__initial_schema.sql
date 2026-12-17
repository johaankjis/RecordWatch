CREATE EXTENSION IF NOT EXISTS pg_trgm;

CREATE TABLE company (
    cik varchar(10) PRIMARY KEY CHECK (cik ~ '^[0-9]{10}$'),
    name text NOT NULL,
    ticker text NOT NULL
);

CREATE INDEX company_name_trgm_idx ON company USING gin (lower(name) gin_trgm_ops);
CREATE INDEX company_ticker_trgm_idx ON company USING gin (lower(ticker) gin_trgm_ops);

CREATE TABLE filing (
    accession_number varchar(20) PRIMARY KEY,
    cik varchar(10) NOT NULL REFERENCES company (cik),
    form varchar(32) NOT NULL,
    filing_date date NOT NULL,
    primary_document text NOT NULL
);

CREATE INDEX filing_company_date_idx ON filing (cik, filing_date DESC, accession_number DESC);

CREATE TABLE watch (
    id uuid PRIMARY KEY,
    cik varchar(10) NOT NULL REFERENCES company (cik),
    form varchar(32),
    webhook_url text NOT NULL,
    created_at timestamptz NOT NULL,
    baseline_accessions text[] NOT NULL
);

CREATE INDEX watch_company_idx ON watch (cik);

CREATE TABLE alert (
    id uuid PRIMARY KEY,
    watch_id uuid NOT NULL REFERENCES watch (id) ON DELETE CASCADE,
    accession_number varchar(20) NOT NULL REFERENCES filing (accession_number),
    created_at timestamptz NOT NULL,
    status varchar(16) NOT NULL CHECK (status IN ('PENDING', 'DELIVERING', 'DELIVERED', 'FAILED')),
    attempts integer NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    next_attempt_at timestamptz,
    delivered_at timestamptz,
    last_error text,
    UNIQUE (watch_id, accession_number)
);

CREATE INDEX alert_due_idx ON alert (next_attempt_at, id) WHERE status IN ('PENDING', 'DELIVERING');
