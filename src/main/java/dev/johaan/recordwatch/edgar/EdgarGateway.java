package dev.johaan.recordwatch.edgar;

import java.util.List;

public interface EdgarGateway {
    List<EdgarCompany> fetchCompanies();

    /**
     * Returns the recent submissions snapshot for a ten-digit CIK.
     * Throws EdgarCompanyNotFoundException for a missing issuer and EdgarUnavailableException
     * when a usable response cannot be obtained.
     */
    List<EdgarFiling> fetchRecentFilings(String cik);
}
