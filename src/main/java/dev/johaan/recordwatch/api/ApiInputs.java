package dev.johaan.recordwatch.api;

import java.util.Locale;

public final class ApiInputs {
    public static final String CIK_PATTERN = "[0-9]{1,10}";
    public static final String FORM_PATTERN = "[A-Za-z0-9][A-Za-z0-9 /-]{0,31}";

    private ApiInputs() {
    }

    public static String normalizeCik(String cik) {
        return "0".repeat(10 - cik.length()) + cik;
    }

    public static String normalizeForm(String form) {
        return form == null ? null : form.strip().toUpperCase(Locale.ROOT);
    }
}
