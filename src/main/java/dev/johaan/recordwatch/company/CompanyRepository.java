package dev.johaan.recordwatch.company;

import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

interface CompanyRepository extends JpaRepository<Company, String> {
    @Query(value = "SELECT EXISTS (SELECT 1 FROM company)", nativeQuery = true)
    boolean catalogExists();

    @Query(value = """
            SELECT c.*
            FROM company c
            WHERE lower(c.name) LIKE :pattern ESCAPE '!'
               OR lower(c.tickers) LIKE :pattern ESCAPE '!'
               OR lower(c.name) % :term
               OR lower(c.ticker) % :term
            ORDER BY CASE
                WHEN :term = ANY(string_to_array(lower(c.tickers), ',')) THEN 0
                WHEN lower(c.name) LIKE :prefix ESCAPE '!' THEN 1
                WHEN lower(c.name) LIKE :pattern ESCAPE '!' OR lower(c.tickers) LIKE :pattern ESCAPE '!' THEN 2
                ELSE 3
            END,
            greatest(similarity(lower(c.name), :term), similarity(lower(c.ticker), :term)) DESC,
            c.cik
            LIMIT 25
            """, nativeQuery = true)
    List<Company> search(@Param("term") String term, @Param("pattern") String pattern,
                         @Param("prefix") String prefix);
}
