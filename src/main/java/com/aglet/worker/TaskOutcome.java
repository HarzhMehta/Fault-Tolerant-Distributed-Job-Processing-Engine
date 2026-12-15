package com.aglet.worker;

import java.util.List;
import java.util.Map;

public record TaskOutcome(
    Map<String, Integer> counts,
    List<String> outputArtifactRefs
) {
    public TaskOutcome {
        counts = Map.copyOf(counts);
        outputArtifactRefs = List.copyOf(outputArtifactRefs);
    }
}
