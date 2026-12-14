package com.aglet.workload.csv;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CsvReconciliationTaskTest {
    @TempDir
    Path temporaryDirectory;

    @Test
    void reconcilesMatchesMismatchesMissingDuplicatesAndInvalidRows()
        throws Exception {
        Path bank = write("bank.csv", """
            source,row_number,shared_key,customer_id,amount,currency,validation_error
            BANK,1,matched-1,customer-1,10.00,USD,
            BANK,2,different-1,customer-2,15.00,USD,
            BANK,3,bank-only,customer-3,7.00,USD,
            BANK,4,duplicate,customer-4,9.00,USD,
            BANK,5,duplicate,customer-5,11.00,USD,
            BANK,6,,customer-6,bad,USD,amount must be a decimal
            """);
        Path ledger = write("ledger.csv", """
            source,row_number,shared_key,customer_id,amount,currency,validation_error
            LEDGER,1,matched-1,customer-1,10.00,USD,
            LEDGER,2,different-1,customer-2,18.50,USD,
            LEDGER,3,ledger-only,customer-7,4.00,USD,
            LEDGER,4,duplicate,customer-8,20.00,USD,
            """);
        Path output = temporaryDirectory.resolve("result.csv");

        CsvReconciliationTask.Summary summary =
            new CsvReconciliationTask().execute(bank, ledger, output);

        assertEquals(1, summary.count("MATCHED"));
        assertEquals(1, summary.count("AMOUNT_MISMATCH"));
        assertEquals(2, summary.count("MISSING_SIDE"));
        assertEquals(3, summary.count("DUPLICATE"));
        assertEquals(1, summary.count("INVALID"));
        List<String> lines = Files.readAllLines(output);
        assertTrue(lines.stream().anyMatch(line ->
            line.contains("AMOUNT_MISMATCH,different-1")
                && line.contains(",3.50,,")
        ));
    }

    private Path write(String name, String contents) throws Exception {
        Path file = temporaryDirectory.resolve(name);
        Files.writeString(file, contents);
        return file;
    }
}
