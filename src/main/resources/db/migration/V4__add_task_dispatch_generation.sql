ALTER TABLE tasks
    ADD COLUMN assignment_generation INTEGER NOT NULL DEFAULT 0,
    ADD CONSTRAINT tasks_assignment_generation_nonnegative
        CHECK (assignment_generation >= 0);

ALTER TABLE task_attempts
    ADD COLUMN coordinator_epoch BIGINT NOT NULL DEFAULT 0,
    ADD CONSTRAINT task_attempts_coordinator_epoch_nonnegative
        CHECK (coordinator_epoch >= 0);
