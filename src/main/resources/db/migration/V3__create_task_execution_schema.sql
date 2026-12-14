ALTER TABLE jobs
    ADD COLUMN updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    ADD COLUMN result_payload JSONB,
    ADD COLUMN failure_reason TEXT,
    ADD COLUMN cancellation_requested_at TIMESTAMPTZ;

CREATE TABLE workers (
    id UUID PRIMARY KEY,
    worker_name TEXT NOT NULL,
    status TEXT NOT NULL DEFAULT 'ACTIVE',
    capabilities JSONB NOT NULL DEFAULT '{}'::jsonb,
    registered_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_heartbeat_at TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT workers_status_valid CHECK (
        status IN ('ACTIVE', 'DRAINING', 'LOST')
    ),
    CONSTRAINT workers_capabilities_object CHECK (
        jsonb_typeof(capabilities) = 'object'
    )
);

CREATE TABLE tasks (
    id UUID PRIMARY KEY,
    job_id UUID NOT NULL REFERENCES jobs(id) ON DELETE CASCADE,
    task_key TEXT NOT NULL,
    task_type TEXT NOT NULL,
    status TEXT NOT NULL DEFAULT 'PENDING',
    priority INTEGER NOT NULL DEFAULT 0,
    parameters JSONB NOT NULL DEFAULT '{}'::jsonb,
    input_artifact_refs JSONB NOT NULL DEFAULT '[]'::jsonb,
    attempt_count INTEGER NOT NULL DEFAULT 0,
    max_attempts INTEGER NOT NULL,
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    current_fencing_token BIGINT NOT NULL DEFAULT 0,
    result_payload JSONB,
    output_artifact_refs JSONB NOT NULL DEFAULT '[]'::jsonb,
    failure_reason TEXT,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT tasks_job_key_unique UNIQUE (job_id, task_key),
    CONSTRAINT tasks_job_id_unique UNIQUE (job_id, id),
    CONSTRAINT tasks_status_valid CHECK (
        status IN (
            'PENDING',
            'RUNNING',
            'SUCCEEDED',
            'RETRY_WAIT',
            'FAILED',
            'CANCELLED'
        )
    ),
    CONSTRAINT tasks_attempt_count_nonnegative CHECK (attempt_count >= 0),
    CONSTRAINT tasks_max_attempts_positive CHECK (max_attempts > 0),
    CONSTRAINT tasks_fencing_token_nonnegative CHECK (
        current_fencing_token >= 0
    ),
    CONSTRAINT tasks_parameters_object CHECK (
        jsonb_typeof(parameters) = 'object'
    ),
    CONSTRAINT tasks_input_artifacts_array CHECK (
        jsonb_typeof(input_artifact_refs) = 'array'
    ),
    CONSTRAINT tasks_output_artifacts_array CHECK (
        jsonb_typeof(output_artifact_refs) = 'array'
    )
);

CREATE TABLE task_dependencies (
    job_id UUID NOT NULL,
    task_id UUID NOT NULL,
    depends_on_task_id UUID NOT NULL,

    PRIMARY KEY (task_id, depends_on_task_id),
    CONSTRAINT task_dependencies_not_self CHECK (task_id <> depends_on_task_id),
    CONSTRAINT task_dependencies_task_fk
        FOREIGN KEY (job_id, task_id)
        REFERENCES tasks(job_id, id)
        ON DELETE CASCADE,
    CONSTRAINT task_dependencies_predecessor_fk
        FOREIGN KEY (job_id, depends_on_task_id)
        REFERENCES tasks(job_id, id)
        ON DELETE CASCADE
);

CREATE TABLE task_attempts (
    id UUID PRIMARY KEY,
    job_id UUID NOT NULL,
    task_id UUID NOT NULL,
    worker_id UUID NOT NULL REFERENCES workers(id),
    attempt_number INTEGER NOT NULL,
    fencing_token BIGINT NOT NULL,
    status TEXT NOT NULL DEFAULT 'RUNNING',
    started_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    lease_expires_at TIMESTAMPTZ NOT NULL,
    finished_at TIMESTAMPTZ,
    result_payload JSONB,
    output_artifact_refs JSONB NOT NULL DEFAULT '[]'::jsonb,
    error_code TEXT,
    error_message TEXT,

    CONSTRAINT task_attempts_task_fk
        FOREIGN KEY (job_id, task_id)
        REFERENCES tasks(job_id, id)
        ON DELETE CASCADE,
    CONSTRAINT task_attempts_number_unique UNIQUE (task_id, attempt_number),
    CONSTRAINT task_attempts_fencing_unique UNIQUE (task_id, fencing_token),
    CONSTRAINT task_attempts_number_positive CHECK (attempt_number > 0),
    CONSTRAINT task_attempts_fencing_positive CHECK (fencing_token > 0),
    CONSTRAINT task_attempts_status_valid CHECK (
        status IN (
            'RUNNING',
            'SUCCEEDED',
            'FAILED',
            'LEASE_EXPIRED',
            'CANCELLED'
        )
    ),
    CONSTRAINT task_attempts_finished_state CHECK (
        (status = 'RUNNING' AND finished_at IS NULL)
        OR (status <> 'RUNNING' AND finished_at IS NOT NULL)
    ),
    CONSTRAINT task_attempts_output_artifacts_array CHECK (
        jsonb_typeof(output_artifact_refs) = 'array'
    )
);

CREATE INDEX tasks_ready_scan
    ON tasks (job_id, priority DESC, created_at)
    WHERE status IN ('PENDING', 'RETRY_WAIT');

CREATE INDEX task_dependencies_predecessor_lookup
    ON task_dependencies (depends_on_task_id);

CREATE INDEX task_attempts_expired_leases
    ON task_attempts (lease_expires_at)
    WHERE status = 'RUNNING';

CREATE INDEX workers_heartbeat_scan
    ON workers (last_heartbeat_at)
    WHERE status = 'ACTIVE';

CREATE INDEX jobs_status_scan
    ON jobs (status, created_at);
