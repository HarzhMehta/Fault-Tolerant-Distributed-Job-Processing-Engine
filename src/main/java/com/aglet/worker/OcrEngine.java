package com.aglet.worker;

import java.io.IOException;
import java.nio.file.Path;

@FunctionalInterface
interface OcrEngine {
    String recognize(Path image, String language) throws IOException;
}
