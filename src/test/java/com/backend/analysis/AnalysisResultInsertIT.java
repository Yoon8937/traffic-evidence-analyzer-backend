package com.backend.analysis;

import com.backend.exception.CallbackConflictException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest
@TestPropertySource(properties = "app.analysis.scheduler.enabled=false")
class AnalysisResultInsertIT {

    private static final UUID VIDEO_ID = UUID.fromString("41000000-0000-4000-8000-000000000001");
    private static final UUID JOB_ID = UUID.fromString("41000000-0000-4000-8000-000000000002");
    private static final String EMAIL = "result-insert-it@example.com";
    private static final String USERNAME = "result_insert_it";
    private static final String OBJECT_KEY = "videos/result-insert-it.MOV";

    @Autowired
    private AnalysisResultPersistService persistService;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private ObjectMapper objectMapper;

    @BeforeEach
    void insertProcessingJob() {
        deleteFixture();
        jdbcTemplate.update(
                "INSERT INTO users (username, email, password, created_at) VALUES (?, ?, ?, CURRENT_TIMESTAMP)",
                USERNAME,
                EMAIL,
                "result-insert-it-unused"
        );
        Long userId = jdbcTemplate.queryForObject(
                "SELECT id FROM users WHERE email = ?",
                Long.class,
                EMAIL
        );
        jdbcTemplate.update(
                """
                INSERT INTO videos (
                    id, user_id, original_filename, s3_key, file_size, content_type
                ) VALUES (?, ?, ?, ?, ?, ?)
                """,
                VIDEO_ID,
                userId,
                "result-insert-it.MOV",
                OBJECT_KEY,
                1L,
                "video/quicktime"
        );
        jdbcTemplate.update(
                "INSERT INTO analysis_jobs (id, video_id, status) VALUES (?, ?, 'PROCESSING')",
                JOB_ID,
                VIDEO_ID
        );
    }

    @AfterEach
    void deleteFixture() {
        jdbcTemplate.update("DELETE FROM analysis_results WHERE analysis_job_id = ?", JOB_ID);
        jdbcTemplate.update("DELETE FROM analysis_jobs WHERE id = ?", JOB_ID);
        jdbcTemplate.update("DELETE FROM videos WHERE id = ? OR s3_key = ?", VIDEO_ID, OBJECT_KEY);
        jdbcTemplate.update("DELETE FROM users WHERE email = ? OR username = ?", EMAIL, USERNAME);
    }

    @Test
    void completedCallbackInsertsOneResultAndCompletesJob() {
        persistService.persistFromCallback(JOB_ID, completedPayload(12));

        assertEquals(1, resultCount());
        assertEquals(AnalysisJob.STATUS_COMPLETED, jobStatus());
        assertEquals(JOB_ID, resultJobId());
        assertNotNull(resultId());
        assertEquals(Boolean.TRUE, resultFlag("is_valid"));
        assertEquals(Boolean.TRUE, resultFlag("violation_detected"));
        assertNull(jdbcTemplate.queryForObject(
                "SELECT result_s3_key FROM analysis_results WHERE analysis_job_id = ?",
                String.class,
                JOB_ID
        ));
        assertEquals(Boolean.TRUE, jdbcTemplate.queryForObject(
                "SELECT created_at IS NOT NULL FROM analysis_results WHERE analysis_job_id = ?",
                Boolean.class,
                JOB_ID
        ));
        String stored = resultJson();
        assertTrue(stored.contains("\"type\": \"CROSSED\""), stored);
        assertTrue(stored.contains("\"signal_state\": null"), stored);
        assertTrue(stored.contains("\"evidence_s3_key\": null"), stored);
    }

    @Test
    void duplicateCallbackDoesNotInsertAgain() {
        JsonNode payload = completedPayload(12);
        persistService.persistFromCallback(JOB_ID, payload);
        UUID resultId = resultId();
        String stored = resultJson();

        persistService.persistFromCallback(JOB_ID, payload);

        assertEquals(1, resultCount());
        assertEquals(resultId, resultId());
        assertEquals(stored, resultJson());
        assertEquals(AnalysisJob.STATUS_COMPLETED, jobStatus());
    }

    @Test
    void differentPayloadConflictsAndKeepsTheInsertedRow() {
        persistService.persistFromCallback(JOB_ID, completedPayload(12));
        UUID resultId = resultId();
        String stored = resultJson();

        CallbackConflictException conflict = assertThrows(
                CallbackConflictException.class,
                () -> persistService.persistFromCallback(JOB_ID, completedPayload(99))
        );

        assertEquals("RESULT_CONFLICT", conflict.getCode());
        assertEquals(1, resultCount());
        assertEquals(resultId, resultId());
        assertEquals(stored, resultJson());
        assertEquals(AnalysisJob.STATUS_COMPLETED, jobStatus());
    }

    @Test
    void failedJobDoesNotInsert() {
        jdbcTemplate.update(
                "UPDATE analysis_jobs SET status = 'FAILED', error_code = 'ANALYSIS_FAILED' WHERE id = ?",
                JOB_ID
        );

        CallbackConflictException conflict = assertThrows(
                CallbackConflictException.class,
                () -> persistService.persistFromCallback(JOB_ID, completedPayload(12))
        );

        assertEquals("JOB_STATUS_CONFLICT", conflict.getCode());
        assertEquals(0, resultCount());
        assertEquals(AnalysisJob.STATUS_FAILED, jobStatus());
    }

    @Test
    void concurrentDuplicateCallbacksInsertOneRow() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<Future<?>>();
        try {
            for (int i = 0; i < 2; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    assertTrue(start.await(10, TimeUnit.SECONDS));
                    persistService.persistFromCallback(JOB_ID, completedPayload(12));
                    return null;
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            for (Future<?> future : futures) {
                future.get(20, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertEquals(1, resultCount());
        assertEquals(AnalysisJob.STATUS_COMPLETED, jobStatus());
    }

    private JsonNode completedPayload(int frames) {
        return objectMapper.readTree(
                "{\"job_id\":\"" + JOB_ID + "\",\"status\":\"COMPLETED\","
                        + "\"finished_at\":\"2026-11-24T04:05:00Z\",\"is_valid\":true,"
                        + "\"summary\":{\"frames\":" + frames + ",\"violation_count\":1},"
                        + "\"events\":[{\"type\":\"CROSSED\",\"frame\":4,\"track_id\":9,"
                        + "\"signal_state\":null,\"evidence_s3_key\":null}],"
                        + "\"result_video_s3_key\":null}"
        );
    }

    private int resultCount() {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM analysis_results WHERE analysis_job_id = ?",
                Integer.class,
                JOB_ID
        );
        return count == null ? 0 : count;
    }

    private UUID resultId() {
        return jdbcTemplate.queryForObject(
                "SELECT id FROM analysis_results WHERE analysis_job_id = ?",
                UUID.class,
                JOB_ID
        );
    }

    private UUID resultJobId() {
        return jdbcTemplate.queryForObject(
                "SELECT analysis_job_id FROM analysis_results WHERE analysis_job_id = ?",
                UUID.class,
                JOB_ID
        );
    }

    private String resultJson() {
        return jdbcTemplate.queryForObject(
                "SELECT CAST(result_data AS text) FROM analysis_results WHERE analysis_job_id = ?",
                String.class,
                JOB_ID
        );
    }

    private Boolean resultFlag(String column) {
        return jdbcTemplate.queryForObject(
                "SELECT " + column + " FROM analysis_results WHERE analysis_job_id = ?",
                Boolean.class,
                JOB_ID
        );
    }

    private String jobStatus() {
        return jdbcTemplate.queryForObject(
                "SELECT status FROM analysis_jobs WHERE id = ?",
                String.class,
                JOB_ID
        );
    }
}
