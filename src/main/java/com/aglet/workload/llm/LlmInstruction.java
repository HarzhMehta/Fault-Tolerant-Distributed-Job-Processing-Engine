package com.aglet.workload.llm;

public final class LlmInstruction {
    public static final int MAX_LENGTH = 4_096;

    private LlmInstruction() { }

    public static String validate(String instruction) {
        if (instruction == null || instruction.isBlank()) {
            throw new IllegalArgumentException(
                "instruction must be a non-empty string."
            );
        }
        String normalized = instruction.trim();
        if (normalized.length() > MAX_LENGTH) {
            throw new IllegalArgumentException(
                "instruction must not exceed 4096 characters."
            );
        }
        return normalized;
    }
}
