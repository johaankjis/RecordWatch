package dev.johaan.recordwatch.company;

import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.util.List;

@Entity
@Table(name = "company")
public class Company {
    @Id
    private String cik;
    private String name;
    private String ticker;
    private String tickers;

    protected Company() {
    }

    Company(String cik, String name, List<String> symbols) {
        this.cik = cik;
        this.name = name;
        this.ticker = symbols.get(0);
        this.tickers = String.join(",", symbols);
    }

    public String getCik() {
        return cik;
    }

    public String getName() {
        return name;
    }

    public String getTicker() {
        return ticker;
    }

    String tickerList() {
        return tickers;
    }

    public List<String> getTickers() {
        return List.of(tickers.split(","));
    }
}
