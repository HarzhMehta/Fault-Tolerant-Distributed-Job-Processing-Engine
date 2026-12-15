package com.aglet.workload.ocr;

import java.util.regex.Pattern;

public final class OcrLanguage {
    public static final String DEFAULT = "eng";
    private static final Pattern SUPPORTED_FORMAT =
        Pattern.compile("[a-z]{3}(\\+[a-z]{3})*");

    private OcrLanguage() { }

    public static String validate(String language) {
        if (language == null || !SUPPORTED_FORMAT.matcher(language).matches()) {
            throw new IllegalArgumentException(
                "OCR language must be one or more three-letter language codes."
            );
        }
        return language;
    }
}
