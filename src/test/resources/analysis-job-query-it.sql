-- AnalysisJobQueryIT only. The application does not run this file.
-- Repeat runs delete these rows and insert them again.

DELETE FROM analysis_results
WHERE analysis_job_id IN (
    '20000000-0000-4000-8000-000000000003'::uuid,
    '20000000-0000-4000-8000-000000000004'::uuid,
    '20000000-0000-4000-8000-000000000006'::uuid
)
   OR analysis_job_id IN (
    SELECT id
    FROM analysis_jobs
    WHERE video_id IN (
        SELECT id
        FROM videos
        WHERE s3_key IN (
            'query-it/completed.MOV',
            'query-it/completed-no-result.MOV',
            'query-it/other-user.MOV'
        )
    )
);

DELETE FROM analysis_jobs
WHERE id IN (
    '20000000-0000-4000-8000-000000000003'::uuid,
    '20000000-0000-4000-8000-000000000004'::uuid,
    '20000000-0000-4000-8000-000000000006'::uuid
)
   OR video_id IN (
    SELECT id
    FROM videos
    WHERE id IN (
        '20000000-0000-4000-8000-000000000013'::uuid,
        '20000000-0000-4000-8000-000000000014'::uuid,
        '20000000-0000-4000-8000-000000000016'::uuid
    )
       OR s3_key IN (
        'query-it/completed.MOV',
        'query-it/completed-no-result.MOV',
        'query-it/other-user.MOV'
    )
);

DELETE FROM videos
WHERE id IN (
    '20000000-0000-4000-8000-000000000013'::uuid,
    '20000000-0000-4000-8000-000000000014'::uuid,
    '20000000-0000-4000-8000-000000000016'::uuid
)
   OR s3_key IN (
    'query-it/completed.MOV',
    'query-it/completed-no-result.MOV',
    'query-it/other-user.MOV'
);

-- 01.create_table.sql inserts users.id = 1 without moving the identity sequence.
SELECT setval(
    pg_get_serial_sequence('users', 'id'),
    (SELECT GREATEST(COALESCE(MAX(id), 1), 1) FROM users)
);

INSERT INTO users (username, email, password, created_at)
SELECT 'query_owner', 'query_owner@example.com', 'query-it-unused', CURRENT_TIMESTAMP
WHERE NOT EXISTS (
    SELECT 1 FROM users WHERE lower(email) = lower('query_owner@example.com')
);

INSERT INTO users (username, email, password, created_at)
SELECT 'query_neighbor', 'query_neighbor@example.com', 'query-it-unused', CURRENT_TIMESTAMP
WHERE NOT EXISTS (
    SELECT 1 FROM users WHERE lower(email) = lower('query_neighbor@example.com')
);

INSERT INTO videos (
    id, user_id, original_filename, s3_key, file_size, content_type
)
SELECT
    '20000000-0000-4000-8000-000000000013'::uuid,
    u.id,
    'completed.MOV',
    'query-it/completed.MOV',
    1,
    'video/quicktime'
FROM users u
WHERE lower(u.email) = lower('query_owner@example.com');

INSERT INTO videos (
    id, user_id, original_filename, s3_key, file_size, content_type
)
SELECT
    '20000000-0000-4000-8000-000000000014'::uuid,
    u.id,
    'completed-no-result.MOV',
    'query-it/completed-no-result.MOV',
    1,
    'video/quicktime'
FROM users u
WHERE lower(u.email) = lower('query_owner@example.com');

INSERT INTO videos (
    id, user_id, original_filename, s3_key, file_size, content_type
)
SELECT
    '20000000-0000-4000-8000-000000000016'::uuid,
    u.id,
    'other-user.MOV',
    'query-it/other-user.MOV',
    1,
    'video/quicktime'
FROM users u
WHERE lower(u.email) = lower('query_neighbor@example.com');

INSERT INTO analysis_jobs (id, video_id, status, retry_count, finished_at)
VALUES
    (
        '20000000-0000-4000-8000-000000000003'::uuid,
        '20000000-0000-4000-8000-000000000013'::uuid,
        'COMPLETED',
        0,
        CURRENT_TIMESTAMP
    ),
    (
        '20000000-0000-4000-8000-000000000004'::uuid,
        '20000000-0000-4000-8000-000000000014'::uuid,
        'COMPLETED',
        0,
        CURRENT_TIMESTAMP
    ),
    (
        '20000000-0000-4000-8000-000000000006'::uuid,
        '20000000-0000-4000-8000-000000000016'::uuid,
        'COMPLETED',
        0,
        CURRENT_TIMESTAMP
    );

INSERT INTO analysis_results (
    id, analysis_job_id, is_valid, violation_detected, result_data
)
VALUES (
    '20000000-0000-4000-8000-000000000023'::uuid,
    '20000000-0000-4000-8000-000000000003'::uuid,
    TRUE,
    TRUE,
    '{"status":"COMPLETED"}'::jsonb
);
