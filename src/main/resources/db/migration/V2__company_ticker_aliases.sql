ALTER TABLE company ADD COLUMN tickers text;
UPDATE company SET tickers = ticker;
ALTER TABLE company ALTER COLUMN tickers SET NOT NULL;

CREATE INDEX company_tickers_trgm_idx ON company USING gin (lower(tickers) gin_trgm_ops);
