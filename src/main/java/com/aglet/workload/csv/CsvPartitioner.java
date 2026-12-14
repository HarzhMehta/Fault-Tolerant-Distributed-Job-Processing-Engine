package com.aglet.workload.csv;

import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVPrinter;
import org.apache.commons.csv.CSVRecord;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class CsvPartitioner {
    private static final CSVFormat INPUT_FORMAT = CSVFormat.RFC4180.builder()
        .setHeader()
        .setSkipHeaderRecord(true)
        .build();
    private static final CSVFormat OUTPUT_FORMAT = CSVFormat.RFC4180;
    private static final List<String> OUTPUT_HEADERS = List.of(
        "source",
        "row_number",
        "shared_key",
        "customer_id",
        "amount",
        "currency",
        "validation_error"
    );

    private final int partitionCount;

    public CsvPartitioner(int partitionCount) {
        if (partitionCount < 1 || partitionCount > 64) {
            throw new IllegalArgumentException("partitionCount must be between 1 and 64.");
        }
        this.partitionCount = partitionCount;
    }

    public List<Partition> partition(
        Reader bankStatement,
        Reader ledger,
        Path outputDirectory
    ) throws IOException {
        Files.createDirectories(outputDirectory);

        try (CSVParser bankParser = INPUT_FORMAT.parse(bankStatement);
             CSVParser ledgerParser = INPUT_FORMAT.parse(ledger);
             PartitionWriters writers = new PartitionWriters(outputDirectory)) {
            Map<String, Integer> bankHeaders = normalizeHeaders(bankParser);
            Map<String, Integer> ledgerHeaders = normalizeHeaders(ledgerParser);
            String bankKey = sharedKeyHeader(bankHeaders);
            String ledgerKey = sharedKeyHeader(ledgerHeaders);
            if (!bankKey.equals(ledgerKey)) {
                throw new IllegalArgumentException(
                    "Both CSV files must use the same shared key header."
                );
            }

            validateRequiredHeaders(bankHeaders, bankKey);
            validateRequiredHeaders(ledgerHeaders, ledgerKey);
            writeRows(bankParser, bankHeaders, bankKey, "BANK", writers);
            writeRows(ledgerParser, ledgerHeaders, ledgerKey, "LEDGER", writers);
            return writers.partitions();
        }
    }

    private void writeRows(
        CSVParser parser,
        Map<String, Integer> headers,
        String keyHeader,
        String source,
        PartitionWriters writers
    ) throws IOException {
        for (CSVRecord record : parser) {
            String key = value(record, headers.get(keyHeader)).trim();
            String customerId = value(record, headers.get("customer_id")).trim();
            String amount = value(record, headers.get("amount")).trim();
            String currency = value(record, headers.get("currency")).trim();
            List<String> errors = validateRow(key, customerId, amount, currency);
            int partition = key.isEmpty()
                ? (int) Math.floorMod(record.getRecordNumber(), partitionCount)
                : Math.floorMod(key.hashCode(), partitionCount);

            writers.print(
                partition,
                source,
                record.getRecordNumber(),
                key,
                customerId,
                amount,
                currency,
                String.join("; ", errors)
            );
        }
    }

    private List<String> validateRow(
        String key,
        String customerId,
        String amount,
        String currency
    ) {
        List<String> errors = new ArrayList<>();
        if (key.isEmpty()) {
            errors.add("shared key is required");
        }
        if (customerId.isEmpty()) {
            errors.add("customer_id is required");
        }
        if (currency.isEmpty()) {
            errors.add("currency is required");
        }
        if (amount.isEmpty()) {
            errors.add("amount is required");
        } else {
            try {
                if (new BigDecimal(amount).signum() < 0) {
                    errors.add("amount must be non-negative");
                }
            } catch (NumberFormatException e) {
                errors.add("amount must be a decimal");
            }
        }
        return errors;
    }

    private Map<String, Integer> normalizeHeaders(CSVParser parser) {
        Map<String, Integer> headers = new HashMap<>();
        List<String> names = parser.getHeaderNames();
        for (int index = 0; index < names.size(); index++) {
            String normalized = names.get(index).trim().toLowerCase(Locale.ROOT);
            if (normalized.isEmpty() || headers.putIfAbsent(normalized, index) != null) {
                throw new IllegalArgumentException("CSV contains an empty or duplicate header.");
            }
        }
        return headers;
    }

    private String sharedKeyHeader(Map<String, Integer> headers) {
        boolean transactionId = headers.containsKey("transaction_id");
        boolean utrNumber = headers.containsKey("utr_number");
        if (transactionId == utrNumber) {
            throw new IllegalArgumentException(
                "CSV must contain exactly one of transaction_id or utr_number."
            );
        }
        return transactionId ? "transaction_id" : "utr_number";
    }

    private void validateRequiredHeaders(Map<String, Integer> headers, String keyHeader) {
        for (String required : List.of(keyHeader, "customer_id", "amount", "currency")) {
            if (!headers.containsKey(required)) {
                throw new IllegalArgumentException("CSV is missing required header: " + required);
            }
        }
    }

    private String value(CSVRecord record, int columnIndex) {
        return columnIndex < record.size() ? record.get(columnIndex) : "";
    }

    public record Partition(
        int index,
        Path bankStatementFile,
        Path ledgerFile,
        long bankStatementRows,
        long ledgerRows
    ) { }

    private final class PartitionWriters implements AutoCloseable {
        private final CSVPrinter[] bankPrinters = new CSVPrinter[partitionCount];
        private final CSVPrinter[] ledgerPrinters = new CSVPrinter[partitionCount];
        private final Path[] bankFiles = new Path[partitionCount];
        private final Path[] ledgerFiles = new Path[partitionCount];
        private final long[] bankRows = new long[partitionCount];
        private final long[] ledgerRows = new long[partitionCount];

        private PartitionWriters(Path outputDirectory) throws IOException {
            try {
                for (int index = 0; index < partitionCount; index++) {
                    bankFiles[index] = outputDirectory.resolve("bank-" + index + ".csv");
                    ledgerFiles[index] = outputDirectory.resolve("ledger-" + index + ".csv");
                    bankPrinters[index] = newPrinter(bankFiles[index]);
                    ledgerPrinters[index] = newPrinter(ledgerFiles[index]);
                    bankPrinters[index].printRecord(OUTPUT_HEADERS);
                    ledgerPrinters[index].printRecord(OUTPUT_HEADERS);
                }
            } catch (IOException | RuntimeException e) {
                close();
                throw e;
            }
        }

        private CSVPrinter newPrinter(Path file) throws IOException {
            Writer writer = Files.newBufferedWriter(
                file,
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE
            );
            return new CSVPrinter(writer, OUTPUT_FORMAT);
        }

        private void print(int partition, String source, Object... values) throws IOException {
            boolean isBank = source.equals("BANK");
            List<Object> row = new ArrayList<>(values.length + 1);
            row.add(source);
            row.addAll(Arrays.asList(values));
            (isBank ? bankPrinters[partition] : ledgerPrinters[partition]).printRecord(row);
            if (isBank) {
                bankRows[partition]++;
            } else {
                ledgerRows[partition]++;
            }
        }

        private List<Partition> partitions() {
            List<Partition> partitions = new ArrayList<>(partitionCount);
            for (int index = 0; index < partitionCount; index++) {
                partitions.add(new Partition(
                    index,
                    bankFiles[index],
                    ledgerFiles[index],
                    bankRows[index],
                    ledgerRows[index]
                ));
            }
            return List.copyOf(partitions);
        }

        @Override
        public void close() throws IOException {
            IOException failure = null;
            for (CSVPrinter printer : bankPrinters) {
                failure = close(printer, failure);
            }
            for (CSVPrinter printer : ledgerPrinters) {
                failure = close(printer, failure);
            }
            if (failure != null) {
                throw failure;
            }
        }

        private IOException close(CSVPrinter printer, IOException failure) {
            if (printer == null) {
                return failure;
            }
            try {
                printer.close();
            } catch (IOException e) {
                if (failure == null) {
                    return e;
                }
                failure.addSuppressed(e);
            }
            return failure;
        }
    }
}
