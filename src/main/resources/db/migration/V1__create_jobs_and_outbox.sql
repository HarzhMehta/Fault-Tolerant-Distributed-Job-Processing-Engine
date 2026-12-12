CREATE TABLE jobs (
    id UUID PRIMARY KEY,
    workload_type TEXT NOT NULL,
    status TEXT NOT NULL DEFAULT 'PLANNING',
    request_payload JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT jobs_status_valid CHECK (
        status IN (
            'PLANNING',
            'QUEUED',
            'RUNNING',
            'SUCCEEDED',
            'FAILED',
            'CANCELLED',
            'PLANNING_FAILED'
        )
    )
);

CREATE TABLE outbox_events (
    id UUID PRIMARY KEY,
    job_id UUID NOT NULL REFERENCES jobs(id),
    event_type TEXT NOT NULL,
    payload JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    published_at TIMESTAMPTZ
);

CREATE UNIQUE INDEX outbox_one_planning_event_per_job
    ON outbox_events (job_id)
    WHERE event_type = 'JOB_PLANNING_REQUESTED';