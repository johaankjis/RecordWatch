package dev.johaan.recordwatch.edgar;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.type.LogicalType;

import java.io.IOException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Turns SEC payloads into gateway records. Unknown fields are ignored; anything wrong with a field
 * that is used rejects the whole payload, so callers never see a partial snapshot.
 */
final class EdgarPayloadParser {
    private static final Pattern ACCESSION_NUMBER = Pattern.compile("[0-9]{10}-[0-9]{2}-[0-9]{6}");
    private static final long MAX_CIK = 9_999_999_999L;
    private static final int MAX_FORM_LENGTH = 32;

    // Private mapper: strictness here must not depend on, or leak into, the web layer's mapper.
    private final ObjectMapper mapper = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .withCoercionConfig(LogicalType.Textual, config -> config
                    .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                    .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                    .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail))
            .build();

    List<EdgarCompany> parseCompanies(byte[] body) {
        Map<String, CompanyEntry> entries;
        try {
            entries = mapper.readValue(body, new TypeReference<LinkedHashMap<String, CompanyEntry>>() {
            });
        } catch (IOException e) {
            throw new EdgarUnavailableException("SEC EDGAR returned an unreadable company list", e);
        }
        require(entries != null && !entries.isEmpty(), "company list is empty");

        List<EdgarCompany> companies = new ArrayList<>(entries.size());
        for (CompanyEntry entry : entries.values()) {
            require(entry != null, "company entry is null");
            require(entry.cik() != null && entry.cik() > 0 && entry.cik() <= MAX_CIK, "company CIK is invalid");
            require(hasText(entry.ticker()), "company ticker is missing");
            require(hasText(entry.title()), "company name is missing");
            companies.add(new EdgarCompany("%010d".formatted(entry.cik()), entry.ticker(), entry.title()));
        }
        return List.copyOf(companies);
    }

    List<EdgarFiling> parseRecentFilings(String cik, byte[] body) {
        Submissions submissions;
        try {
            submissions = mapper.readValue(body, Submissions.class);
        } catch (IOException e) {
            throw new EdgarUnavailableException("SEC EDGAR returned unreadable submissions for CIK " + cik, e);
        }
        require(submissions != null, "submissions are null");
        require(submissions.cik() == null || isSameCik(cik, submissions.cik().asText()),
                "submissions belong to a different CIK");
        require(submissions.filings() != null && submissions.filings().recent() != null,
                "submissions have no filings.recent");

        Recent recent = submissions.filings().recent();
        require(recent.accessionNumber() != null && recent.form() != null
                        && recent.filingDate() != null && recent.primaryDocument() != null,
                "filings.recent is missing a column");
        int size = recent.accessionNumber().size();
        require(recent.form().size() == size && recent.filingDate().size() == size
                        && recent.primaryDocument().size() == size,
                "filings.recent columns differ in length");

        Map<String, EdgarFiling> filings = new LinkedHashMap<>();
        for (int i = 0; i < size; i++) {
            String accession = recent.accessionNumber().get(i);
            String form = recent.form().get(i);
            String primaryDocument = recent.primaryDocument().get(i);
            require(accession != null && ACCESSION_NUMBER.matcher(accession).matches(),
                    "accession number is invalid");
            require(hasText(form) && form.length() <= MAX_FORM_LENGTH, "form is invalid");
            // SEC leaves this empty for some (mostly old or paper) filings; only absence is an error.
            require(primaryDocument != null, "primary document is null");

            EdgarFiling filing = new EdgarFiling(accession, form, parseDate(recent.filingDate().get(i)),
                    primaryDocument);
            EdgarFiling previous = filings.putIfAbsent(accession, filing);
            require(previous == null || previous.equals(filing), "accession number repeats with different data");
        }
        return List.copyOf(filings.values());
    }

    private static LocalDate parseDate(String value) {
        require(value != null, "filing date is null");
        try {
            return LocalDate.parse(value);
        } catch (DateTimeParseException e) {
            throw new EdgarUnavailableException("Malformed SEC EDGAR response: filing date is invalid", e);
        }
    }

    private static boolean isSameCik(String expected, String actual) {
        return actual.matches("[0-9]{1,10}") && Long.parseLong(actual) == Long.parseLong(expected);
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static void require(boolean condition, String problem) {
        if (!condition) {
            throw new EdgarUnavailableException("Malformed SEC EDGAR response: " + problem);
        }
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record CompanyEntry(@JsonProperty("cik_str") Long cik, String ticker, String title) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Submissions(JsonNode cik, Filings filings) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Filings(Recent recent) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Recent(
            List<String> accessionNumber,
            List<String> form,
            List<String> filingDate,
            List<String> primaryDocument) {
    }
}
