package com.aglet.worker;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

import javax.imageio.ImageIO;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OcrDocumentHandlerTest {
    @TempDir
    Path tempDirectory;

    @Test
    void extractsEmbeddedPdfTextWithoutCallingTesseract() throws Exception {
        Path pdf = tempDirectory.resolve("text.pdf");
        try (PDDocument document = new PDDocument()) {
            PDPage page = new PDPage();
            document.addPage(page);
            try (PDPageContentStream content =
                     new PDPageContentStream(document, page)) {
                content.beginText();
                content.setFont(
                    new PDType1Font(Standard14Fonts.FontName.HELVETICA),
                    12
                );
                content.newLineAtOffset(25, 700);
                content.showText("invoice number 42");
                content.endText();
            }
            document.save(pdf.toFile());
        }

        AtomicInteger ocrCalls = new AtomicInteger();
        OcrDocumentHandler handler = new OcrDocumentHandler((image, language) -> {
            ocrCalls.incrementAndGet();
            return "unexpected OCR";
        });

        OcrDocumentHandler.Extraction result =
            handler.extract(pdf, tempDirectory, "eng");

        assertEquals(0, ocrCalls.get());
        assertEquals(1, result.pages());
        assertEquals("invoice number 42", result.text());
    }

    @Test
    void rendersScannedPdfPagesAndCollectsOcrText() throws Exception {
        Path pdf = tempDirectory.resolve("scanned.pdf");
        try (PDDocument document = new PDDocument()) {
            document.addPage(new PDPage());
            document.save(pdf.toFile());
        }

        AtomicInteger ocrCalls = new AtomicInteger();
        OcrDocumentHandler handler = new OcrDocumentHandler((image, language) -> {
            assertTrue(Files.size(image) > 0);
            assertEquals("eng", language);
            ocrCalls.incrementAndGet();
            return "recognized invoice text";
        });

        OcrDocumentHandler.Extraction result =
            handler.extract(pdf, tempDirectory, "eng");

        assertEquals(1, ocrCalls.get());
        assertEquals(1, result.pages());
        assertEquals("recognized invoice text", result.text());
    }

    @Test
    void rejectsUnsupportedAndEmptyInputs() throws Exception {
        Path unsupported = tempDirectory.resolve("document.bin");
        Files.writeString(unsupported, "not a supported document");
        Path empty = tempDirectory.resolve("empty.pdf");
        Files.createFile(empty);
        OcrDocumentHandler handler =
            new OcrDocumentHandler((image, language) -> "unused");

        assertThrows(
            IOException.class,
            () -> handler.extract(unsupported, tempDirectory, "eng")
        );
        assertThrows(
            IOException.class,
            () -> handler.extract(empty, tempDirectory, "eng")
        );
    }

    @Test
    void recognizesOneRasterImageAndRunsOcr() throws Exception {
        Path image = tempDirectory.resolve("input.png");
        ImageIO.write(
            new BufferedImage(4, 4, BufferedImage.TYPE_INT_RGB),
            "png",
            image.toFile()
        );
        OcrDocumentHandler handler =
            new OcrDocumentHandler((recognizedImage, language) -> "image text");

        OcrDocumentHandler.Extraction result =
            handler.extract(image, tempDirectory, "eng");

        assertEquals(1, result.pages());
        assertEquals("image text", result.text());
    }

    @Test
    void rejectsPdfPagesThatWouldRenderBeyondThePixelLimit() throws Exception {
        Path pdf = tempDirectory.resolve("oversized-page.pdf");
        try (PDDocument document = new PDDocument()) {
            document.addPage(new PDPage(new PDRectangle(30_000, 30_000)));
            document.save(pdf.toFile());
        }
        OcrDocumentHandler handler =
            new OcrDocumentHandler((image, language) -> "unused");

        assertThrows(
            IOException.class,
            () -> handler.extract(pdf, tempDirectory, "eng")
        );
    }
}
