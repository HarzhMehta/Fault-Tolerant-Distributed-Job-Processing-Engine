package com.aglet.worker;

import com.aglet.workload.ocr.OcrLanguage;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

final class TesseractOcrEngine implements OcrEngine {
    private static final long DEFAULT_TIMEOUT_SECONDS = 120;
    private static final long MAX_TIMEOUT_SECONDS = 3_600;
    private static final long MAX_OUTPUT_BYTES = 5_000_000;

    private final String command;
    private final Duration timeout;

    TesseractOcrEngine() {
        this(
            environmentOrDefault("AGLET_TESSERACT_COMMAND", "tesseract"),
            Duration.ofSeconds(timeoutSeconds())
        );
    }

    TesseractOcrEngine(String command, Duration timeout) {
        if (command == null || command.isBlank()) {
            throw new IllegalArgumentException(
                "Tesseract command must not be blank."
            );
        }
        if (timeout == null || timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException(
                "Tesseract timeout must be positive."
            );
        }
        this.command = command;
        this.timeout = timeout;
    }

    @Override
    public String recognize(Path image, String language) throws IOException {
        OcrLanguage.validate(language);
        Path stdout = Files.createTempFile(
            image.getParent(),
            "aglet-tesseract-",
            ".txt"
        );
        Path stderr = Files.createTempFile(
            image.getParent(),
            "aglet-tesseract-",
            ".log"
        );

        try {
            Process process = new ProcessBuilder(
                command,
                image.toString(),
                "stdout",
                "-l",
                language,
                "--psm",
                "3"
            ).redirectOutput(stdout.toFile())
                .redirectError(stderr.toFile())
                .start();

            boolean finished;
            try {
                finished = process.waitFor(
                    timeout.toMillis(),
                    TimeUnit.MILLISECONDS
                );
            } catch (InterruptedException e) {
                process.destroyForcibly();
                Thread.currentThread().interrupt();
                throw new IOException("Tesseract execution was interrupted.", e);
            }
            if (!finished) {
                process.destroyForcibly();
                try {
                    if (!process.waitFor(5, TimeUnit.SECONDS)) {
                        throw new IOException(
                            "Tesseract did not stop after being terminated."
                        );
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException(
                        "Tesseract timeout cleanup was interrupted.",
                        e
                    );
                }
                throw new IOException(
                    "Tesseract exceeded its " + timeout.toSeconds()
                        + " second timeout."
                );
            }
            if (process.exitValue() != 0) {
                throw new IOException(
                    "Tesseract exited with status " + process.exitValue()
                        + ": " + readBounded(stderr, 4_096)
                );
            }
            if (Files.size(stdout) > MAX_OUTPUT_BYTES) {
                throw new IOException(
                    "Tesseract output exceeds the 5 MB document limit."
                );
            }
            return Files.readString(stdout, StandardCharsets.UTF_8);
        } finally {
            Files.deleteIfExists(stdout);
            Files.deleteIfExists(stderr);
        }
    }

    private static long timeoutSeconds() {
        String value = System.getenv("AGLET_OCR_TIMEOUT_SECONDS");
        if (value == null || value.isBlank()) {
            return DEFAULT_TIMEOUT_SECONDS;
        }
        try {
            long seconds = Long.parseLong(value);
            if (seconds < 1 || seconds > MAX_TIMEOUT_SECONDS) {
                throw new IllegalStateException(
                    "AGLET_OCR_TIMEOUT_SECONDS must be between 1 and "
                        + MAX_TIMEOUT_SECONDS + "."
                );
            }
            return seconds;
        } catch (NumberFormatException e) {
            throw new IllegalStateException(
                "AGLET_OCR_TIMEOUT_SECONDS must be an integer.",
                e
            );
        }
    }

    private static String environmentOrDefault(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }

    private static String readBounded(Path path, int maximumBytes)
        throws IOException {
        try (InputStream input = Files.newInputStream(path)) {
            return new String(input.readNBytes(maximumBytes), StandardCharsets.UTF_8)
                .strip();
        }
    }
}
