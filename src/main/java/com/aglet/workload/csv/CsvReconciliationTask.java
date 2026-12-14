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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

public final class CsvReconciliationTask {
    private static final CSVFormat INPUT_FORMAT = CSVFormat.RFC4180.builder()
        .setHeader()
        .setSkipHeaderRecord(true)
        .build();
    private static final List<String> OUTPUT_HEADERS = List.of(
        "status",
        "shared_key",
        "bank_row_number",
        "ledger_row_number",
        "bank_customer_id",
        "ledger_customer_id",
        "bank_amount",
        "ledger_amount",
        "currency",
        "amount_difference",
        "source",
        "details"
    );

    public Summary execute(Path bankFile, Path ledgerFile, Path outputFile)
        throws IOException {
        List<Row> bankRows = readRows(bankFile, "BANK");
        List<Row> ledgerRows = readRows(ledgerFile, "LEDGER");
        Map<String, List<Row>> bankByKey = groupValidRows(bankRows);
        Map<String, List<Row>> ledgerByKey = groupValidRows(ledgerRows);
        Map<String, Integer> counts = new HashMap<>();

        try (Writer writer = Files.newBufferedWriter(outputFile);
             CSVPrinter printer = new CSVPrinter(writer, CSVFormat.RFC4180)) {
            printer.printRecord(OUTPUT_HEADERS);
            writeInvalidRows(printer, bankRows, counts);
            writeInvalidRows(printer, ledgerRows, counts);

            TreeMap<String, Boolean> keys = new TreeMap<>();
            bankByKey.keySet().forEach(key -> keys.put(key, Boolean.TRUE));
            ledgerByKey.keySet().forEach(key -> keys.put(key, Boolean.TRUE));
            for (String key : keys.keySet()) {
                List<Row> bank = bankByKey.getOrDefault(key, List.of());
                List<Row> ledger = ledgerByKey.getOrDefault(key, List.of());
                if (bank.size() > 1 || ledger.size() > 1) {
                    writeRows(printer, bank, ledger, "DUPLICATE", counts);
                } else if (bank.isEmpty()) {
                    writeRows(printer, List.of(), ledger, "MISSING_SIDE", counts);
                } else if (ledger.isEmpty()) {
                    writeRows(printer, bank, List.of(), "MISSING_SIDE", counts);
                } else if (!bank.getFirst().currency().equals(ledger.getFirst().currency())) {
                    writeRows(
                        printer,
                        bank,
                        ledger,
                        "INVALID",
                        counts,
                        "Bank and ledger currencies differ."
                    );
                } else {
                    Row bankRow = bank.getFirst();
                    Row ledgerRow = ledger.getFirst();
                    BigDecimal difference =
                        new BigDecimal(ledgerRow.amount())
                            .subtract(new BigDecimal(bankRow.amount()));
                    String status = difference.signum() == 0
                        ? "MATCHED"
                        : "AMOUNT_MISMATCH";
                    printer.printRecord(
                        status,
                        key,
                        bankRow.rowNumber(),
                        ledgerRow.rowNumber(),
                        bankRow.customerId(),
                        ledgerRow.customerId(),
                        bankRow.amount(),
                        ledgerRow.amount(),
                        bankRow.currency(),
                        difference.toPlainString(),
                        "",
                        ""
                    );
                    increment(counts, status);
                }
            }
        }
        return new Summary(Map.copyOf(counts));
    }

    private List<Row> readRows(Path file, String expectedSource) throws IOException {
        try (Reader reader = Files.newBufferedReader(file);
             CSVParser parser = INPUT_FORMAT.parse(reader)) {
            Map<String, Integer> headers = new HashMap<>();
            List<String> names = parser.getHeaderNames();
            for (int index = 0; index < names.size(); index++) {
                String name = names.get(index).trim();
                if (headers.putIfAbsent(name, index) != null) {
                    throw new IllegalArgumentException(
                        "Partition contains duplicate CSV headers."
                    );
                }
            }
            for (String required : List.of(
                    "source",
                    "row_number",
                    "shared_key",
                    "customer_id",
                    "amount",
                    "currency",
                    "validation_error"
                )) {
                if (!headers.containsKey(required)) {
                    throw new IllegalArgumentException(
                        "Partition is missing column: " + required
                    );
                }
            }

            List<Row> rows = new ArrayList<>();
            for (CSVRecord record : parser) {
                String source = record.get(headers.get("source"));
                if (!expectedSource.equals(source)) {
                    throw new IllegalArgumentException(
                        "Partition row has an unexpected source: " + source
                    );
                }
                long rowNumber;
                try {
                    rowNumber = Long.parseLong(record.get(headers.get("row_number")));
                } catch (NumberFormatException e) {
                    throw new IllegalArgumentException(
                        "Partition row number is invalid.",
                        e
                    );
                }
                if (rowNumber < 1) {
                    throw new IllegalArgumentException(
                        "Partition row number must be positive."
                    );
                }
                rows.add(new Row(
                    source,
                    rowNumber,
                    record.get(headers.get("shared_key")),
                    record.get(headers.get("customer_id")),
                    record.get(headers.get("amount")),
                    record.get(headers.get("currency")),
                    record.get(headers.get("validation_error"))
                ));
            }
            return rows;
        }
    }

    private Map<String, List<Row>> groupValidRows(List<Row> rows) {
        Map<String, List<Row>> grouped = new TreeMap<>();
        rows.stream()
            .filter(row -> row.validationError().isEmpty())
            .sorted(Comparator.comparingLong(Row::rowNumber))
            .forEach(row -> grouped.computeIfAbsent(
                row.sharedKey(),
                ignored -> new ArrayList<>()
            ).add(row));
        return grouped;
    }

    private void writeInvalidRows(
        CSVPrinter printer,
        List<Row> rows,
        Map<String, Integer> counts
    ) throws IOException {
        for (Row row : rows) {
            if (!row.validationError().isEmpty()) {
                writeRows(
                    printer,
                    "BANK".equals(row.source()) ? List.of(row) : List.of(),
                    "LEDGER".equals(row.source()) ? List.of(row) : List.of(),
                    "INVALID",
                    counts,
                    row.validationError()
                );
            }
        }
    }

    private void writeRows(
        CSVPrinter printer,
        List<Row> bankRows,
        List<Row> ledgerRows,
        String status,
        Map<String, Integer> counts
    ) throws IOException {
        writeRows(printer, bankRows, ledgerRows, status, counts, "");
    }

    private void writeRows(
        CSVPrinter printer,
        List<Row> bankRows,
        List<Row> ledgerRows,
        String status,
        Map<String, Integer> counts,
        String details
    ) throws IOException {
        for (Row row : bankRows) {
            printer.printRecord(
                status,
                row.sharedKey(),
                row.rowNumber(),
                "",
                row.customerId(),
                "",
                row.amount(),
                "",
                row.currency(),
                "",
                row.source(),
                details
            );
            increment(counts, status);
        }
        for (Row row : ledgerRows) {
            printer.printRecord(
                status,
                row.sharedKey(),
                "",
                row.rowNumber(),
                "",
                row.customerId(),
                "",
                row.amount(),
                row.currency(),
                "",
                row.source(),
                details
            );
            increment(counts, status);
        }
    }

    private void increment(Map<String, Integer> counts, String status) {
        counts.merge(status, 1, Integer::sum);
    }

    private record Row(
        String source,
        long rowNumber,
        String sharedKey,
        String customerId,
        String amount,
        String currency,
        String validationError
    ) { }

    public record Summary(Map<String, Integer> counts) {
        public int count(String status) {
            return counts.getOrDefault(status, 0);
        }
    }
}
