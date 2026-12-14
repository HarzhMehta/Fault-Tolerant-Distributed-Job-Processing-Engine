package com.aglet.workload.csv;

import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.StringReader;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CsvPartitionerTest {
    @TempDir
    Path tempDirectory;

    @Test
    void partitionsBothInputsBySharedKeyAndKeepsInvalidRows() throws Exception {
        CsvPartitioner partitioner = new CsvPartitioner(4);
        List<CsvPartitioner.Partition> partitions = partitioner.partition(
            new StringReader("""
                utr_number,customer_id,amount,currency
                key-1,c-1,12.50,USD
                key-2,,not-a-number,USD
                """),
            new StringReader("""
                utr_number,customer_id,amount,currency
                key-1,c-1,13.00,USD
                """),
            tempDirectory
        );

        int bankPartition = findPartition(partitions, "bankStatement", "key-1");
        int ledgerPartition = findPartition(partitions, "ledger", "key-1");
        assertEquals(bankPartition, ledgerPartition);

        CsvPartitioner.Partition invalidPartition = partitions.get(
            findPartition(partitions, "bankStatement", "key-2")
        );
        CSVRecord invalidRow = readRecords(invalidPartition.bankStatementFile()).get(0);
        assertFalse(invalidRow.get("validation_error").isBlank());
        assertEquals("not-a-number", invalidRow.get("amount"));
    }

    @Test
    void rejectsInputsThatUseDifferentSharedKeyHeaders() {
        CsvPartitioner partitioner = new CsvPartitioner(2);

        assertThrows(IllegalArgumentException.class, () -> partitioner.partition(
            new StringReader("""
                transaction_id,customer_id,amount,currency
                key-1,c-1,12.50,USD
                """),
            new StringReader("""
                utr_number,customer_id,amount,currency
                key-1,c-1,12.50,USD
                """),
            tempDirectory
        ));
    }

    @Test
    void rejectsMissingRequiredHeaders() {
        CsvPartitioner partitioner = new CsvPartitioner(2);

        assertThrows(IllegalArgumentException.class, () -> partitioner.partition(
            new StringReader("""
                transaction_id,customer_id,amount
                key-1,c-1,12.50
                """),
            new StringReader("""
                transaction_id,customer_id,amount
                key-1,c-1,12.50
                """),
            tempDirectory
        ));
    }

    private int findPartition(
        List<CsvPartitioner.Partition> partitions,
        String source,
        String sharedKey
    ) throws Exception {
        for (CsvPartitioner.Partition partition : partitions) {
            Path file = source.equals("bankStatement")
                ? partition.bankStatementFile()
                : partition.ledgerFile();
            for (CSVRecord record : readRecords(file)) {
                if (record.get("shared_key").equals(sharedKey)) {
                    return partition.index();
                }
            }
        }
        throw new AssertionError("Could not find shared key " + sharedKey);
    }

    private List<CSVRecord> readRecords(Path file) throws Exception {
        try (CSVParser parser = CSVFormat.RFC4180.builder()
            .setHeader()
            .setSkipHeaderRecord(true)
            .build()
            .parse(java.nio.file.Files.newBufferedReader(file))) {
            return parser.getRecords();
        }
    }
}
