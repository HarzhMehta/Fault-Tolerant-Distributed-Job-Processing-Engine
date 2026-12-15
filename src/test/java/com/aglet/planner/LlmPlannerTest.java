package com.aglet.planner;

import com.aglet.workload.WorkloadTypes;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class LlmPlannerTest {
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void plansOneLlmTaskWithInstructionAndTextArtifact() throws Exception {
        LlmPlanner planner = new LlmPlanner(null);
        UUID jobId = UUID.randomUUID();
        var event = objectMapper.readTree("""
            {
              "workloadType":"llm-extraction",
              "parameters":{"instruction":"Extract the invoice number"},
              "artifactRefs":{"text":"507f1f77bcf86cd799439011"}
            }
            """);

        var task = planner.plan(jobId, event).get(0);
        var assignment = objectMapper.readTree(task.assignmentPayloadJson());

        assertEquals(WorkloadTypes.LLM_EXTRACT_JSON, task.taskType());
        assertEquals(
            "Extract the invoice number",
            objectMapper.readTree(task.parametersJson())
                .get("instruction").asText()
        );
        assertEquals(jobId.toString(), assignment.get("jobId").asText());
        assertEquals(
            "text",
            assignment.get("inputArtifactRefs").get(0).get("role").asText()
        );
    }

    @Test
    void rejectsMissingInstructionAndInvalidArtifactReference()
        throws Exception {
        LlmPlanner planner = new LlmPlanner(null);
        var missingInstruction = objectMapper.readTree("""
            {
              "workloadType":"llm-extraction",
              "parameters":{},
              "artifactRefs":{"text":"507f1f77bcf86cd799439011"}
            }
            """);
        var invalidReference = objectMapper.readTree("""
            {
              "workloadType":"llm-extraction",
              "parameters":{"instruction":"Extract fields"},
              "artifactRefs":{"text":"not-an-object-id"}
            }
            """);

        assertThrows(
            IllegalArgumentException.class,
            () -> planner.plan(UUID.randomUUID(), missingInstruction)
        );
        assertThrows(
            IllegalArgumentException.class,
            () -> planner.plan(UUID.randomUUID(), invalidReference)
        );
    }
}
