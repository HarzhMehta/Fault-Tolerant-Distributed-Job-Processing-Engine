package com.aglet.workload;

public final class WorkloadTypes {
    public static final String CSV_TRANSACTIONS = "csv-transactions";
    public static final String CSV_RECONCILE_PARTITION =
        "CSV_RECONCILE_PARTITION";
    public static final String DOCUMENT_OCR = "document-ocr";
    public static final String OCR_DOCUMENT = "OCR_DOCUMENT";
    public static final String LLM_EXTRACTION = "llm-extraction";
    public static final String LLM_EXTRACT_JSON = "LLM_EXTRACT_JSON";

    private WorkloadTypes() { }
}
