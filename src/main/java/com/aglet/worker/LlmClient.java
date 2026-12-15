package com.aglet.worker;

import java.io.IOException;

@FunctionalInterface
interface LlmClient {
    String extractJson(String instruction, String documentText)
        throws IOException;
}
