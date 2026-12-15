package com.aglet.worker;

import com.aglet.artifact.GridFsArtifactStore;
import com.aglet.persistence.TaskClaim;

import java.io.IOException;
import java.nio.file.Path;

public interface WorkerTaskHandler {
    String taskType();

    TaskOutcome execute(
        TaskClaim claim,
        Path workDirectory,
        GridFsArtifactStore artifactStore
    ) throws IOException;
}
