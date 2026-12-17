package dev.johaan.recordwatch.edgar;

import java.time.LocalDate;

public record EdgarFiling(String accessionNumber, String form, LocalDate filingDate, String primaryDocument) {
}
