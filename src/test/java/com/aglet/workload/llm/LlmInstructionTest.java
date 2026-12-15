package com.aglet.workload.llm;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class LlmInstructionTest {
    @Test
    void trimsValidInstructionsAndRejectsEmptyOrOversizedValues() {
        assertEquals(
            "Extract fields",
            LlmInstruction.validate("  Extract fields  ")
        );
        assertThrows(
            IllegalArgumentException.class,
            () -> LlmInstruction.validate(" ")
        );
        assertThrows(
            IllegalArgumentException.class,
            () -> LlmInstruction.validate("x".repeat(4_097))
        );
    }
}
