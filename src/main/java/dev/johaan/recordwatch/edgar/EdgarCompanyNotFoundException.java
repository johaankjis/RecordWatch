package dev.johaan.recordwatch.edgar;

public class EdgarCompanyNotFoundException extends RuntimeException {
    public EdgarCompanyNotFoundException(String cik) {
        super("SEC EDGAR has no submissions for CIK " + cik);
    }
}
