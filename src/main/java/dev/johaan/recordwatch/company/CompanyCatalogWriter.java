package dev.johaan.recordwatch.company;

import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
class CompanyCatalogWriter {
    private final JdbcTemplate jdbc;

    CompanyCatalogWriter(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public void upsert(List<Company> companies) {
        jdbc.batchUpdate("""
                INSERT INTO company (cik, name, ticker, tickers) VALUES (?, ?, ?, ?)
                ON CONFLICT (cik) DO UPDATE SET
                    name = EXCLUDED.name, ticker = EXCLUDED.ticker, tickers = EXCLUDED.tickers
                WHERE (company.name, company.ticker, company.tickers)
                   IS DISTINCT FROM (EXCLUDED.name, EXCLUDED.ticker, EXCLUDED.tickers)
                """, companies, 500, (statement, company) -> {
            statement.setString(1, company.getCik());
            statement.setString(2, company.getName());
            statement.setString(3, company.getTicker());
            statement.setString(4, company.tickerList());
        });
    }
}
