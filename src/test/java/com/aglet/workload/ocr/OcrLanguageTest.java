package com.aglet.workload.ocr;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class OcrLanguageTest {
    @Test
    void acceptsLanguageCodesAndRejectsArbitraryInput() {
        assertEquals("eng", OcrLanguage.validate("eng"));
        assertEquals("eng+fra", OcrLanguage.validate("eng+fra"));
        assertThrows(
            IllegalArgumentException.class,
            () -> OcrLanguage.validate("english")
        );
        assertThrows(
            IllegalArgumentException.class,
            () -> OcrLanguage.validate("eng;cmd")
        );
    }
}
