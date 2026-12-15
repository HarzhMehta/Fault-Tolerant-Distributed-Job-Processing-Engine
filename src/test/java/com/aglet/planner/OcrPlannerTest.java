package com.aglet.planner;

import com.aglet.workload.WorkloadTypes;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class OcrPlannerTest {
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void plansOneOcrTaskWithDocumentAndLanguage() throws Exception {
        OcrPlanner planner = new OcrPlanner(null);
        UUID jobId = UUID.randomUUID();
        var event = objectMapper.readTree("""
            {
              "workloadType":"document-ocr",
              "parameters":{"language":"fra"},
              "artifactRefs":{"document":"507f1f77bcf86cd799439011"}
            }
            """);

        var task = planner.plan(jobId, event).get(0);
        var assignment = objectMapper.readTree(task.assignmentPayloadJson());

        assertEquals(WorkloadTypes.OCR_DOCUMENT, task.taskType());
        assertEquals(
            "fra",
            objectMapper.readTree(task.parametersJson()).get("language").asText()
        );
        assertEquals(jobId.toString(), assignment.get("jobId").asText());
        assertEquals(
            "507f1f77bcf86cd799439011",
            assignment.get("inputArtifactRefs").get(0)
                .get("artifactRef").asText()
        );
    }

    @Test
    void rejectsUnsupportedLanguageAndExtraArtifactRoles() throws Exception {
        OcrPlanner planner = new OcrPlanner(null);
        var invalidLanguage = objectMapper.readTree("""
            {
              "workloadType":"document-ocr",
              "parameters":{"language":"english"},
              "artifactRefs":{"document":"ref"}
            }
            """);
        var extraRole = objectMapper.readTree("""
            {
              "workloadType":"document-ocr",
              "parameters":{},
              "artifactRefs":{"document":"ref","other":"ref"}
            }
            """);
        var invalidArtifactReference = objectMapper.readTree("""
            {
              "workloadType":"document-ocr",
              "parameters":{},
              "artifactRefs":{"document":"not-an-object-id"}
            }
            """);

        assertThrows(
            IllegalArgumentException.class,
            () -> planner.plan(UUID.randomUUID(), invalidLanguage)
        );
        assertThrows(
            IllegalArgumentException.class,
            () -> planner.plan(UUID.randomUUID(), extraRole)
        );
        assertThrows(
            IllegalArgumentException.class,
            () -> planner.plan(UUID.randomUUID(), invalidArtifactReference)
        );
    }
}
