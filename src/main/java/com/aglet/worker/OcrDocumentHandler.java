package com.aglet.worker;

import com.aglet.artifact.GridFsArtifactStore;
import com.aglet.persistence.TaskClaim;
import com.aglet.workload.WorkloadTypes;
import com.aglet.workload.ocr.OcrLanguage;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.bson.types.ObjectId;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class OcrDocumentHandler implements WorkerTaskHandler {
    public static final String TASK_TYPE = WorkloadTypes.OCR_DOCUMENT;
    private static final Set<String> INPUT_ROLES = Set.of("document");
    private static final long MAX_DOCUMENT_BYTES = 100_000_000;
    private static final int MAX_PDF_PAGES = 100;
    private static final int RENDER_DPI = 200;
    private static final int MAX_TEXT_CHARACTERS = 5_000_000;
    private static final long MAX_IMAGE_PIXELS = 40_000_000;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final OcrEngine ocrEngine;

    public OcrDocumentHandler() {
        this(new TesseractOcrEngine());
    }

    OcrDocumentHandler(OcrEngine ocrEngine) {
        this.ocrEngine = ocrEngine;
    }

    @Override
    public String taskType() {
        return TASK_TYPE;
    }

    @Override
    public TaskOutcome execute(
        TaskClaim claim,
        Path workDirectory,
        GridFsArtifactStore artifactStore
    ) throws IOException {
        String artifactRef = parseInputArtifactRef(
            claim.inputArtifactRefsJson()
        );
        String language = parseLanguage(claim.parametersJson());
        Path document = workDirectory.resolve("document.input");
        artifactStore.downloadTo(artifactRef, document);
        Extraction extraction = extract(document, workDirectory, language);
        Path resultFile = workDirectory.resolve("ocr-result.txt");
        Files.writeString(resultFile, extraction.text());

        ObjectId artifactId = artifactStore.upload(
            resultFile,
            "task-" + claim.taskId() + "-attempt-"
                + claim.attemptNumber() + ".txt",
            "text/plain; charset=utf-8"
        );
        return new TaskOutcome(
            Map.of(
                "documentsProcessed", 1,
                "pagesProcessed", extraction.pages(),
                "extractedCharacters", extraction.text().length()
            ),
            List.of(artifactId.toHexString())
        );
    }

    Extraction extract(Path document, Path workDirectory, String language)
        throws IOException {
        if (!Files.isRegularFile(document)) {
            throw new IOException("OCR input artifact is not a regular file.");
        }
        long fileSize = Files.size(document);
        if (fileSize == 0 || fileSize > MAX_DOCUMENT_BYTES) {
            throw new IOException(
                "OCR input must be between 1 byte and 100 MB."
            );
        }

        if (isPdf(document)) {
            return extractPdf(document, workDirectory, language);
        }
        if (!isRecognizedImage(document)) {
            throw new IOException(
                "OCR supports PDF, PNG, JPEG, GIF, BMP, and TIFF documents."
            );
        }
        String text = boundedText(ocrEngine.recognize(document, language));
        return new Extraction(text, 1);
    }

    private Extraction extractPdf(
        Path document,
        Path workDirectory,
        String language
    ) throws IOException {
        try (PDDocument pdf = Loader.loadPDF(document.toFile())) {
            int pageCount = pdf.getNumberOfPages();
            if (pageCount < 1 || pageCount > MAX_PDF_PAGES) {
                throw new IOException(
                    "PDF must contain between 1 and " + MAX_PDF_PAGES + " pages."
                );
            }
            String embeddedText = new org.apache.pdfbox.text.PDFTextStripper()
                .getText(pdf)
                .strip();
            if (!embeddedText.isBlank()) {
                return new Extraction(boundedText(embeddedText), pageCount);
            }

            PDFRenderer renderer = new PDFRenderer(pdf);
            StringBuilder text = new StringBuilder();
            for (int page = 0; page < pageCount; page++) {
                ensurePageSize(pdf.getPage(page));
                Path pageImage = Files.createTempFile(
                    workDirectory,
                    "aglet-ocr-page-",
                    ".png"
                );
                try {
                    if (!ImageIO.write(
                            renderer.renderImageWithDPI(page, RENDER_DPI),
                            "png",
                            pageImage.toFile()
                        )) {
                        throw new IOException("Could not render a PDF page as PNG.");
                    }
                    if (page > 0) {
                        text.append(System.lineSeparator());
                    }
                    String pageText = ocrEngine.recognize(pageImage, language);
                    if (pageText == null) {
                        throw new IOException(
                            "OCR engine returned no text result."
                        );
                    }
                    ensureTextLimit(text.length() + pageText.length());
                    text.append(pageText);
                } finally {
                    Files.deleteIfExists(pageImage);
                }
            }
            return new Extraction(text.toString(), pageCount);
        }
    }

    private String parseInputArtifactRef(String json) {
        try {
            JsonNode refs = objectMapper.readTree(json);
            if (refs == null || !refs.isArray() || refs.size() != 1) {
                throw new IllegalArgumentException(
                    "OCR task requires exactly one input artifact."
                );
            }
            JsonNode ref = refs.get(0);
            if (!"document".equals(requiredText(ref, "role"))) {
                throw new IllegalArgumentException(
                    "OCR task input artifact must have role document."
                );
            }
            return requiredText(ref, "artifactRef");
        } catch (IOException e) {
            throw new IllegalArgumentException(
                "OCR task artifact references are not valid JSON.",
                e
            );
        }
    }

    private String parseLanguage(String json) {
        try {
            JsonNode parameters = objectMapper.readTree(json);
            if (parameters == null || !parameters.isObject()) {
                throw new IllegalArgumentException(
                    "OCR task parameters must be an object."
                );
            }
            if (parameters.size() > 1
                    || (parameters.has("language")
                        && !parameters.get("language").isTextual())) {
                throw new IllegalArgumentException(
                    "OCR task language must be a string."
                );
            }
            String language = parameters.has("language")
                ? parameters.get("language").asText()
                : OcrLanguage.DEFAULT;
            return OcrLanguage.validate(language);
        } catch (IOException e) {
            throw new IllegalArgumentException(
                "OCR task parameters are not valid JSON.",
                e
            );
        }
    }

    private String requiredText(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        if (value == null || !value.isTextual() || value.asText().isBlank()) {
            throw new IllegalArgumentException(
                field + " must be a non-empty string."
            );
        }
        return value.asText().trim();
    }

    private boolean isPdf(Path document) throws IOException {
        try (var input = Files.newInputStream(document)) {
            return "%PDF-".equals(
                new String(input.readNBytes(5), java.nio.charset.StandardCharsets.US_ASCII)
            );
        }
    }

    private boolean isRecognizedImage(Path document) throws IOException {
        byte[] prefix;
        try (var input = Files.newInputStream(document)) {
            prefix = input.readNBytes(8);
        }
        boolean recognized = isPng(prefix)
            || isJpeg(prefix)
            || isGif(prefix)
            || isBmp(prefix)
            || isTiff(prefix);
        if (!recognized) {
            return false;
        }

        try (ImageInputStream imageInput =
                 ImageIO.createImageInputStream(document.toFile())) {
            if (imageInput == null) {
                return false;
            }
            Iterator<ImageReader> readers = ImageIO.getImageReaders(imageInput);
            if (!readers.hasNext()) {
                return false;
            }
            ImageReader reader = readers.next();
            try {
                reader.setInput(imageInput, false, true);
                if (reader.getNumImages(true) != 1) {
                    throw new IOException(
                        "OCR accepts single-image raster artifacts only."
                    );
                }
                long pixels = (long) reader.getWidth(0) * reader.getHeight(0);
                if (pixels < 1 || pixels > MAX_IMAGE_PIXELS) {
                    throw new IOException(
                        "Raster image exceeds the 40 million pixel limit."
                    );
                }
                return true;
            } finally {
                reader.dispose();
            }
        }
    }

    private boolean isPng(byte[] prefix) {
        return prefix.length >= 8
            && (prefix[0] & 0xff) == 0x89
            && prefix[1] == 'P'
            && prefix[2] == 'N'
            && prefix[3] == 'G'
            && prefix[4] == 13
            && prefix[5] == 10
            && prefix[6] == 26
            && prefix[7] == 10;
    }

    private boolean isJpeg(byte[] prefix) {
        return prefix.length >= 3
            && (prefix[0] & 0xff) == 0xff
            && (prefix[1] & 0xff) == 0xd8
            && (prefix[2] & 0xff) == 0xff;
    }

    private boolean isGif(byte[] prefix) {
        return prefix.length >= 6
            && prefix[0] == 'G'
            && prefix[1] == 'I'
            && prefix[2] == 'F'
            && prefix[3] == '8'
            && (prefix[4] == '7' || prefix[4] == '9')
            && prefix[5] == 'a';
    }

    private boolean isBmp(byte[] prefix) {
        return prefix.length >= 2 && prefix[0] == 'B' && prefix[1] == 'M';
    }

    private boolean isTiff(byte[] prefix) {
        return prefix.length >= 4
            && ((prefix[0] == 'I' && prefix[1] == 'I'
                    && (prefix[2] == 42 || prefix[2] == 43) && prefix[3] == 0)
                || (prefix[0] == 'M' && prefix[1] == 'M'
                    && prefix[2] == 0 && (prefix[3] == 42 || prefix[3] == 43)));
    }

    private String boundedText(String text) throws IOException {
        if (text == null) {
            throw new IOException("OCR engine returned no text result.");
        }
        ensureTextLimit(text.length());
        return text;
    }

    private void ensureTextLimit(int length) throws IOException {
        if (length > MAX_TEXT_CHARACTERS) {
            throw new IOException("OCR output exceeds the 5 million character limit.");
        }
    }

    private void ensurePageSize(PDPage page) throws IOException {
        double scale = RENDER_DPI / 72.0;
        long width = (long) Math.ceil(page.getMediaBox().getWidth() * scale);
        long height = (long) Math.ceil(page.getMediaBox().getHeight() * scale);
        if (width < 1 || height < 1
                || width > MAX_IMAGE_PIXELS / height) {
            throw new IOException(
                "Rendered PDF page exceeds the 40 million pixel limit."
            );
        }
    }

    record Extraction(String text, int pages) { }
}
