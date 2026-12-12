package com.aglet.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class JobSubmissionRequestTest {
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void parsesValidJobEnvelope() throws Exception {
        JsonNode body = objectMapper.readTree("""
            {
              "workloadType": "csv-transactions",
              "parameters": {"validationMode": "strict"},
              "artifactRefs": ["artifact-123"]
            }
            """);

        JobSubmissionRequest request = JobSubmissionRequest.parse(body);

        assertEquals("csv-transactions", request.workloadType());
        assertEquals("strict", request.parameters().get("validationMode").asText());
        assertEquals(java.util.List.of("artifact-123"), request.artifactRefs());
    }

    @Test
    void rejectsBlankWorkloadType() throws Exception {
        JsonNode body = objectMapper.readTree("""
            {
              "workloadType": " ",
              "parameters": {},
              "artifactRefs": ["artifact-123"]
            }
            """);

        assertThrows(
            IllegalArgumentException.class,
            () -> JobSubmissionRequest.parse(body)
        );
    }

    @Test
    void rejectsEmptyArtifactReferences() throws Exception {
        JsonNode body = objectMapper.readTree("""
            {
              "workloadType": "csv-transactions",
              "parameters": {},
              "artifactRefs": []
            }
            """);

        assertThrows(
            IllegalArgumentException.class,
            () -> JobSubmissionRequest.parse(body)
        );
    }
}
