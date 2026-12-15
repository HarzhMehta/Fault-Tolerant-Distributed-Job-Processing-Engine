package com.aglet.worker;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class LlmExtractionHandlerTest {
    @TempDir
    Path tempDirectory;

    @Test
    void returnsValidatedJsonAndPassesInstructionAndDocumentText()
        throws Exception {
        Path input = tempDirectory.resolve("document.txt");
        Files.writeString(input, "Invoice INV-42 was issued by Aglet.");
        AtomicReference<String> instructionSeen = new AtomicReference<>();
        AtomicReference<String> documentSeen = new AtomicReference<>();
        LlmExtractionHandler handler = new LlmExtractionHandler(
            (instruction, documentText) -> {
                instructionSeen.set(instruction);
                documentSeen.set(documentText);
                return "{\"invoiceNumber\":\"INV-42\"}";
            }
        );

        var result = handler.extract(input, "Extract the invoice number");

        assertEquals("Extract the invoice number", instructionSeen.get());
        assertEquals("Invoice INV-42 was issued by Aglet.", documentSeen.get());
        assertEquals("INV-42", result.get("invoiceNumber").asText());
    }

    @Test
    void rejectsNonObjectJsonAndBlankDocumentText() throws Exception {
        Path input = tempDirectory.resolve("document.txt");
        Files.writeString(input, "valid input");
        LlmExtractionHandler invalidJsonHandler =
            new LlmExtractionHandler((instruction, text) -> "[\"not an object\"]");
        LlmExtractionHandler blankTextHandler =
            new LlmExtractionHandler((instruction, text) -> "{}");
        Path blank = tempDirectory.resolve("blank.txt");
        Files.writeString(blank, "  ");

        assertThrows(
            IOException.class,
            () -> invalidJsonHandler.extract(input, "Extract fields")
        );
        assertThrows(
            IOException.class,
            () -> blankTextHandler.extract(blank, "Extract fields")
        );
    }

    @Test
    void rejectsInputLargerThanTheLocalModelContextLimit() throws Exception {
        Path input = tempDirectory.resolve("oversized.txt");
        Files.writeString(input, "x".repeat(100_001));
        LlmExtractionHandler handler =
            new LlmExtractionHandler((instruction, text) -> "{}");

        assertThrows(
            IOException.class,
            () -> handler.extract(input, "Extract fields")
        );
    }
}
