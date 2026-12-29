package com.backend.analysis;

import com.backend.user.User;
import com.backend.user.UserRepository;
import com.backend.video.Video;
import com.backend.video.VideoRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@SpringBootTest
@TestPropertySource(properties = "app.analysis.scheduler.enabled=false")
class AnalysisJobFirstDispatchClaimIT {

    private static final UUID PROTECTED_JOB_ID = UUID.fromString("2e4a5d27-d7f1-4cfc-bf1e-941d013c6724");
    private static final UUID OPERATIONAL_QUEUE_FULL_JOB = UUID.fromString("88ba45a6-d852-437d-aecc-a6e3db9cf20c");
    private static final LocalDateTime ACCEPTED_AT = LocalDateTime.of(2026, 12, 9, 3, 0);
    private static final String SCHEDULER_OWNER = "11111111-1111-4111-8111-111111111111";

    @Autowired
    private AnalysisJobService analysisJobService;
    @Autowired
    private AnalysisJobClaimService analysisJobClaimService;
    @Autowired
    private AnalysisJobRepository analysisJobRepository;
    @Autowired
    private VideoRepository videoRepository;
    @Autowired
    private UserRepository userRepository;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private DataSource dataSource;

    private Connection operationalGuard;

    @MockitoBean
    private FastApiAnalysisClient fastApiAnalysisClient;

    private UUID videoId;
    private UUID jobId;
    private String email;
    private String objectKey;
    private JobLeaseRow protectedBefore;
    private Map<UUID, JobLeaseRow> foreignBefore;

    @BeforeEach
    void insertPendingJob() {
        lockOperationalJob();
        videoId = UUID.randomUUID();
        jobId = UUID.randomUUID();
        email = "first-dispatch-" + videoId + "@example.com";
        objectKey = "videos/first-dispatch-" + videoId + ".MOV";
        protectedBefore = readRow(PROTECTED_JOB_ID);
        foreignBefore = readRowsExcept(jobId);
        writeTransaction().executeWithoutResult(status -> {
            User user = userRepository.saveAndFlush(new User(
                    "fd" + videoId.toString().replace("-", "").substring(0, 16),
                    email,
                    "first-dispatch-it-unused"
            ));
            Video video = new Video();
            video.setId(videoId);
            video.setUserId(user.getId());
            video.setOriginalFilename("first-dispatch.MOV");
            video.setS3Key(objectKey);
            video.setFileSize(1L);
            video.setContentType("video/quicktime");
            videoRepository.saveAndFlush(video);
            AnalysisJob job = AnalysisJob.pendingJob(videoId);
            job.setId(jobId);
            analysisJobRepository.saveAndFlush(job);
        });
    }

    @AfterEach
    void deleteFixture() {
        try {
            restoreForeignRows();
            jdbcTemplate.update("DELETE FROM analysis_results WHERE analysis_job_id = ?", jobId);
            jdbcTemplate.update("DELETE FROM analysis_jobs WHERE id = ?", jobId);
            jdbcTemplate.update("DELETE FROM videos WHERE id = ?", videoId);
            jdbcTemplate.update("DELETE FROM users WHERE email = ?", email);
            restoreProtectedJob();
        } finally {
            unlockOperationalJob();
        }
    }

    @Test
    void firstClaimIsVisibleBeforeHttpWithoutChangingRetryCount() {
        when(fastApiAnalysisClient.submit(jobId, videoId, objectKey)).thenAnswer(invocation -> {
            JobLeaseRow during = readRow(jobId);
            assertTrue(during.inflight);
            assertNotNull(during.leaseUntil);
            assertTrue(during.leaseUntil.isAfter(LocalDateTime.now()));
            assertNull(during.acceptedAt);
            assertNull(during.errorCode);
            assertEquals(0, during.retryCount);
            assertEquals(AnalysisJob.SCHEDULER_TASK_DISPATCH, during.task);
            assertTrue(during.owner.startsWith(AnalysisJobService.UPLOAD_LEASE_OWNER_PREFIX));
            assertThrows(IllegalArgumentException.class, () -> UUID.fromString(during.owner));
            return accepted();
        });

        dispatch();
    }

    @Test
    void secondClaimFailsWhileLeaseIsValidAndDoesNotPost() {
        SchedulerLease first = analysisJobClaimService.claimUploadDispatch(jobId, 60, uploadOwner());
        assertNotNull(first);

        SchedulerLease second = analysisJobClaimService.claimUploadDispatch(jobId, 60, uploadOwner());
        assertNull(second);
        assertEquals(first.getToken(), readRow(jobId).token);

        AnalysisJob job = reload();
        analysisJobService.dispatchToFastApi(job, objectKey);

        verify(fastApiAnalysisClient, never()).submit(any(), any(), any());
        assertEquals(first.getToken(), readRow(jobId).token);
    }

    @Test
    void schedulerClaimsExpiredInFlightJobOnceWithANewToken() {
        SchedulerLease upload = analysisJobClaimService.claimUploadDispatch(jobId, 60, uploadOwner());
        expireLease();

        List<ClaimedJob> claimed = analysisJobClaimService.claimDispatchJobs(
                20,
                LocalDateTime.now(),
                60,
                SCHEDULER_OWNER
        );

        assertEquals(1, claimed.size());
        assertEquals(jobId, claimed.get(0).getJob().getId());
        assertNotEquals(upload.getToken(), claimed.get(0).getLease().getToken());
        assertEquals(SCHEDULER_OWNER, claimed.get(0).getLease().getOwner());
        assertEquals(AnalysisJob.SCHEDULER_TASK_DISPATCH, claimed.get(0).getLease().getTask());
        assertEquals(claimed.get(0).getLease().getToken(), readRow(jobId).token);
    }

    @Test
    void schedulerDoesNotClaimPendingJobWithNullErrorAndInFlightFalse() {
        List<ClaimedJob> claimed = analysisJobClaimService.claimDispatchJobs(
                20,
                LocalDateTime.now(),
                60,
                SCHEDULER_OWNER
        );

        assertTrue(claimed.stream().noneMatch(item -> jobId.equals(item.getJob().getId())));
        assertTrue(claimed.stream().noneMatch(item -> PROTECTED_JOB_ID.equals(item.getJob().getId())));
        JobLeaseRow row = readRow(jobId);
        assertFalse(row.inflight);
        assertNull(row.leaseUntil);
        assertNull(row.errorCode);
        assertEquals(AnalysisJob.STATUS_PENDING, row.status);
    }

    @Test
    void oldTokenDoesNotSaveOrReleaseTheNewLease() {
        SchedulerLease upload = analysisJobClaimService.claimUploadDispatch(jobId, 60, uploadOwner());
        expireLease();
        List<ClaimedJob> claimed = analysisJobClaimService.claimDispatchJobs(
                20,
                LocalDateTime.now(),
                60,
                SCHEDULER_OWNER
        );
        assertEquals(1, claimed.size());
        SchedulerLease renewed = claimed.get(0).getLease();

        AtomicBoolean ran = new AtomicBoolean(false);
        boolean applied = analysisJobClaimService.applyIfLeaseHeld(upload, current -> {
            ran.set(true);
            current.setAcceptedAt(ACCEPTED_AT);
        }, false);

        assertFalse(applied);
        assertFalse(ran.get());
        assertNull(readRow(jobId).acceptedAt);

        analysisJobClaimService.releaseLease(upload);

        JobLeaseRow row = readRow(jobId);
        assertEquals(renewed.getToken(), row.token);
        assertEquals(SCHEDULER_OWNER, row.owner);
        assertNotNull(row.leaseUntil);
    }

    @Test
    void crashReclaimAtCapDoesNotPostAndMarksRetryExhausted() {
        analysisJobClaimService.claimUploadDispatch(jobId, 60, uploadOwner());
        jdbcTemplate.update(
                "UPDATE analysis_jobs SET retry_count = ?, scheduler_lease_until = ? WHERE id = ?",
                AnalysisJob.MAX_DISPATCH_RESENDS,
                Timestamp.valueOf(LocalDateTime.now().minusMinutes(1)),
                jobId
        );
        when(fastApiAnalysisClient.submit(jobId, videoId, objectKey)).thenReturn(accepted());

        List<ClaimedJob> claimed = analysisJobClaimService.claimDispatchJobs(
                20,
                LocalDateTime.now(),
                60,
                SCHEDULER_OWNER
        );
        assertEquals(1, claimed.size());
        analysisJobService.dispatchToFastApi(claimed.get(0).getJob(), objectKey, claimed.get(0).getLease());

        verify(fastApiAnalysisClient, never()).submit(any(), any(), any());
        JobLeaseRow row = readRow(jobId);
        assertEquals(AnalysisJob.STATUS_FAILED, row.status);
        assertEquals(AnalysisJob.ERROR_DISPATCH_RETRY_EXHAUSTED, row.errorCode);
    }

    @Test
    void unansweredCrashCountsAsOneResendAndPostsOnce() {
        analysisJobClaimService.claimUploadDispatch(jobId, 60, uploadOwner());
        expireLease();
        AtomicInteger posts = new AtomicInteger();
        when(fastApiAnalysisClient.submit(jobId, videoId, objectKey)).thenAnswer(invocation -> {
            posts.incrementAndGet();
            return retryable();
        });

        List<ClaimedJob> claimed = analysisJobClaimService.claimDispatchJobs(
                20,
                LocalDateTime.now(),
                60,
                SCHEDULER_OWNER
        );
        assertEquals(1, claimed.size());
        analysisJobService.dispatchToFastApi(claimed.get(0).getJob(), objectKey, claimed.get(0).getLease());

        assertEquals(1, posts.get());
        JobLeaseRow row = readRow(jobId);
        assertEquals(1, row.retryCount);
        assertEquals(AnalysisJob.STATUS_PENDING, row.status);
        assertEquals(FastApiAcceptanceResult.ERROR_SERVER, row.errorCode);
        assertFalse(row.inflight);
    }

    @Test
    void retryableJobsKeepDelayCapAndPostCount() {
        AtomicInteger posts = new AtomicInteger();
        when(fastApiAnalysisClient.submit(jobId, videoId, objectKey)).thenAnswer(invocation -> {
            posts.incrementAndGet();
            return retryable();
        });

        dispatch();
        assertEquals(1, posts.get());
        assertEquals(0, readRow(jobId).retryCount);
        assertEquals(FastApiAcceptanceResult.ERROR_SERVER, readRow(jobId).errorCode);

        jdbcTemplate.update(
                "UPDATE analysis_jobs SET updated_at = ? WHERE id = ?",
                Timestamp.valueOf(LocalDateTime.now()),
                jobId
        );
        dispatch();
        assertEquals(1, posts.get());
        assertEquals(0, readRow(jobId).retryCount);

        jdbcTemplate.update(
                "UPDATE analysis_jobs SET updated_at = ? WHERE id = ?",
                Timestamp.valueOf(LocalDateTime.now().minusSeconds(2)),
                jobId
        );
        dispatch();
        assertEquals(2, posts.get());
        assertEquals(1, readRow(jobId).retryCount);
        assertEquals(AnalysisJob.STATUS_PENDING, readRow(jobId).status);

        jdbcTemplate.update(
                """
                UPDATE analysis_jobs
                SET retry_count = ?, updated_at = ?, dispatch_inflight = FALSE
                WHERE id = ?
                """,
                AnalysisJob.MAX_DISPATCH_RESENDS,
                Timestamp.valueOf(LocalDateTime.now().minusSeconds(3)),
                jobId
        );
        dispatch();
        assertEquals(2, posts.get());
        JobLeaseRow row = readRow(jobId);
        assertEquals(AnalysisJob.STATUS_FAILED, row.status);
        assertEquals(AnalysisJob.ERROR_DISPATCH_RETRY_EXHAUSTED, row.errorCode);
    }

    @Test
    void httpRunsWithoutADatabaseTransactionOrRowLock() {
        AtomicBoolean transactionDuringHttp = new AtomicBoolean(true);
        when(fastApiAnalysisClient.submit(jobId, videoId, objectKey)).thenAnswer(invocation -> {
            transactionDuringHttp.set(TransactionSynchronizationManager.isActualTransactionActive());
            Integer locked = newTransaction().execute(status -> {
                jdbcTemplate.execute("SET LOCAL lock_timeout = '500ms'");
                return jdbcTemplate.queryForObject(
                        "SELECT 1 FROM analysis_jobs WHERE id = ? FOR UPDATE",
                        Integer.class,
                        jobId
                );
            });
            assertEquals(Integer.valueOf(1), locked);
            assertNull(readRow(jobId).acceptedAt);
            return accepted();
        });

        dispatch();

        assertFalse(transactionDuringHttp.get());
    }

    @Test
    void leaseColumnsAreClearedAfterSavedResult() {
        when(fastApiAnalysisClient.submit(jobId, videoId, objectKey)).thenReturn(accepted());

        dispatch();

        JobLeaseRow row = readRow(jobId);
        assertEquals(ACCEPTED_AT, row.acceptedAt);
        assertEquals(0, row.retryCount);
        assertFalse(row.inflight);
        assertNull(row.leaseUntil);
        assertNull(row.owner);
        assertNull(row.task);
        assertNull(row.token);
    }

    @Test
    void clientErrorAndTimeoutReleaseTheLease() {
        when(fastApiAnalysisClient.submit(jobId, videoId, objectKey)).thenReturn(clientError());
        dispatch();
        JobLeaseRow clientRow = readRow(jobId);
        assertEquals(AnalysisJob.STATUS_FAILED, clientRow.status);
        assertEquals(FastApiAcceptanceResult.ERROR_CLIENT, clientRow.errorCode);
        assertEquals(0, clientRow.retryCount);
        assertFalse(clientRow.inflight);
        assertNull(clientRow.token);

        jdbcTemplate.update(
                """
                UPDATE analysis_jobs
                SET status = ?, error_code = NULL, error_message = NULL, dispatch_inflight = FALSE,
                    scheduler_lease_until = NULL, scheduler_lease_owner = NULL,
                    scheduler_lease_task = NULL, scheduler_lease_token = NULL
                WHERE id = ?
                """,
                AnalysisJob.STATUS_PENDING,
                jobId
        );
        when(fastApiAnalysisClient.submit(jobId, videoId, objectKey)).thenReturn(timeout());
        dispatch();
        JobLeaseRow timeoutRow = readRow(jobId);
        assertEquals(AnalysisJob.STATUS_PENDING, timeoutRow.status);
        assertEquals(FastApiAcceptanceResult.ERROR_TIMEOUT, timeoutRow.errorCode);
        assertEquals(0, timeoutRow.retryCount);
        assertFalse(timeoutRow.inflight);
        assertNull(timeoutRow.token);
    }

    @Test
    void queueFullStaysPendingWithoutIncrementingRetryCount() {
        AtomicInteger posts = new AtomicInteger();
        when(fastApiAnalysisClient.submit(jobId, videoId, objectKey)).thenAnswer(invocation -> {
            posts.incrementAndGet();
            FastApiAcceptanceResult result = new FastApiAcceptanceResult();
            result.setOutcome(FastApiAcceptanceResult.OUTCOME_SERVER_ERROR);
            result.setHttpStatus(503);
            result.setErrorCode(FastApiAcceptanceResult.ERROR_QUEUE_FULL);
            result.setErrorMessage("Too many in-progress jobs");
            return result;
        });

        dispatch();
        assertEquals(1, posts.get());
        JobLeaseRow first = readRow(jobId);
        assertEquals(AnalysisJob.STATUS_PENDING, first.status);
        assertEquals(FastApiAcceptanceResult.ERROR_QUEUE_FULL, first.errorCode);
        assertEquals(0, first.retryCount);
        assertNull(first.acceptedAt);
        assertFalse(first.inflight);

        jdbcTemplate.update(
                "UPDATE analysis_jobs SET updated_at = ? WHERE id = ?",
                Timestamp.valueOf(LocalDateTime.now()),
                jobId
        );
        dispatch();
        assertEquals(1, posts.get());

        jdbcTemplate.update(
                "UPDATE analysis_jobs SET updated_at = ? WHERE id = ?",
                Timestamp.valueOf(LocalDateTime.now().minusSeconds(2)),
                jobId
        );
        dispatch();
        assertEquals(2, posts.get());
        JobLeaseRow again = readRow(jobId);
        assertEquals(AnalysisJob.STATUS_PENDING, again.status);
        assertEquals(FastApiAcceptanceResult.ERROR_QUEUE_FULL, again.errorCode);
        assertEquals(0, again.retryCount);
        assertFalse(again.inflight);
        assertNull(again.token);
    }

    @Test
    void claimDispatchJobsPrefersOlderCreatedAt() {
        UUID newerVideoId = UUID.randomUUID();
        UUID newerJobId = UUID.randomUUID();
        LocalDateTime older = LocalDateTime.now().minusHours(2);
        LocalDateTime newer = LocalDateTime.now().minusMinutes(30);
        try {
            Long userId = jdbcTemplate.queryForObject(
                    "SELECT user_id FROM videos WHERE id = ?",
                    Long.class,
                    videoId
            );
            jdbcTemplate.update(
                    """
                    UPDATE analysis_jobs
                    SET error_code = ?, error_message = ?, created_at = ?, updated_at = ?
                    WHERE id = ?
                    """,
                    FastApiAcceptanceResult.ERROR_QUEUE_FULL,
                    "older",
                    Timestamp.valueOf(older),
                    Timestamp.valueOf(older),
                    jobId
            );
            jdbcTemplate.update(
                    """
                    INSERT INTO videos (
                        id, user_id, original_filename, s3_key, file_size, content_type, created_at, updated_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    newerVideoId,
                    userId,
                    "newer.MOV",
                    "videos/newer-" + newerVideoId + ".MOV",
                    1L,
                    "video/quicktime",
                    Timestamp.valueOf(newer),
                    Timestamp.valueOf(newer)
            );
            jdbcTemplate.update(
                    """
                    INSERT INTO analysis_jobs (
                        id, video_id, status, retry_count, error_code, error_message, created_at, updated_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    newerJobId,
                    newerVideoId,
                    AnalysisJob.STATUS_PENDING,
                    0,
                    FastApiAcceptanceResult.ERROR_QUEUE_FULL,
                    "newer",
                    Timestamp.valueOf(newer),
                    Timestamp.valueOf(newer)
            );

            List<ClaimedJob> claimed = analysisJobClaimService.claimDispatchJobs(
                    1,
                    LocalDateTime.now(),
                    60,
                    SCHEDULER_OWNER
            );

            assertEquals(1, claimed.size());
            assertEquals(jobId, claimed.get(0).getJob().getId());
            analysisJobClaimService.releaseLease(claimed.get(0).getLease());
        } finally {
            analysisJobClaimService.releaseLease(new SchedulerLease(
                    newerJobId,
                    SCHEDULER_OWNER,
                    AnalysisJob.SCHEDULER_TASK_DISPATCH,
                    "unused"
            ));
            jdbcTemplate.update("DELETE FROM analysis_jobs WHERE id = ?", newerJobId);
            jdbcTemplate.update("DELETE FROM videos WHERE id = ?", newerVideoId);
        }
    }

    private void lockOperationalJob() {
        try {
            operationalGuard = dataSource.getConnection();
            operationalGuard.setAutoCommit(false);
            try (PreparedStatement statement = operationalGuard.prepareStatement(
                    "SELECT id FROM analysis_jobs WHERE id = ? FOR UPDATE"
            )) {
                statement.setObject(1, OPERATIONAL_QUEUE_FULL_JOB);
                try (ResultSet resultSet = statement.executeQuery()) {
                    resultSet.next();
                }
            }
        } catch (Exception e) {
            unlockOperationalJob();
            throw new IllegalStateException(e);
        }
    }

    private void unlockOperationalJob() {
        Connection connection = operationalGuard;
        operationalGuard = null;
        if (connection == null) {
            return;
        }
        try {
            connection.rollback();
        } catch (Exception ignored) {
            // The row lock ends when the connection closes.
        } finally {
            try {
                connection.close();
            } catch (Exception ignored) {
                // Closing the guard connection is enough to drop the lock.
            }
        }
    }

    private void dispatch() {
        AnalysisJob job = reload();
        analysisJobService.dispatchToFastApi(job, objectKey);
    }

    private AnalysisJob reload() {
        return readTransaction().execute(status -> analysisJobRepository.findById(jobId).orElseThrow());
    }

    private void expireLease() {
        jdbcTemplate.update(
                "UPDATE analysis_jobs SET scheduler_lease_until = ? WHERE id = ?",
                Timestamp.valueOf(LocalDateTime.now().minusMinutes(1)),
                jobId
        );
    }

    private String uploadOwner() {
        return AnalysisJobService.UPLOAD_LEASE_OWNER_PREFIX + UUID.randomUUID();
    }

    private FastApiAcceptanceResult accepted() {
        FastApiAcceptanceResult result = new FastApiAcceptanceResult();
        result.setOutcome(FastApiAcceptanceResult.OUTCOME_ACCEPTED);
        result.setHttpStatus(202);
        result.setRemoteStatus("ACCEPTED");
        result.setAcceptedAt(ACCEPTED_AT);
        return result;
    }

    private FastApiAcceptanceResult retryable() {
        FastApiAcceptanceResult result = new FastApiAcceptanceResult();
        result.setOutcome(FastApiAcceptanceResult.OUTCOME_SERVER_ERROR);
        result.setHttpStatus(500);
        result.setErrorCode(FastApiAcceptanceResult.ERROR_SERVER);
        result.setErrorMessage("FastAPI returned HTTP 500");
        return result;
    }

    private FastApiAcceptanceResult clientError() {
        FastApiAcceptanceResult result = new FastApiAcceptanceResult();
        result.setOutcome(FastApiAcceptanceResult.OUTCOME_CLIENT_ERROR);
        result.setHttpStatus(400);
        result.setErrorCode(FastApiAcceptanceResult.ERROR_CLIENT);
        result.setErrorMessage("FastAPI returned HTTP 400");
        return result;
    }

    private FastApiAcceptanceResult timeout() {
        FastApiAcceptanceResult result = new FastApiAcceptanceResult();
        result.setOutcome(FastApiAcceptanceResult.OUTCOME_TIMEOUT);
        result.setHttpStatus(0);
        result.setErrorCode(FastApiAcceptanceResult.ERROR_TIMEOUT);
        result.setErrorMessage("FastAPI request timed out");
        return result;
    }

    private JobLeaseRow readRow(UUID id) {
        List<JobLeaseRow> rows = jdbcTemplate.query(
                """
                SELECT status, accepted_at, retry_count, error_code, error_message, dispatch_inflight,
                       scheduler_lease_until, scheduler_lease_owner, scheduler_lease_task, scheduler_lease_token,
                       updated_at
                FROM analysis_jobs
                WHERE id = ?
                """,
                (rs, rowNum) -> new JobLeaseRow(
                        rs.getString("status"),
                        toLocal(rs.getTimestamp("accepted_at")),
                        rs.getInt("retry_count"),
                        rs.getString("error_code"),
                        rs.getString("error_message"),
                        rs.getBoolean("dispatch_inflight"),
                        toLocal(rs.getTimestamp("scheduler_lease_until")),
                        rs.getString("scheduler_lease_owner"),
                        rs.getString("scheduler_lease_task"),
                        rs.getString("scheduler_lease_token"),
                        toLocal(rs.getTimestamp("updated_at"))
                ),
                id
        );
        return rows.isEmpty() ? null : rows.get(0);
    }

    private Map<UUID, JobLeaseRow> readRowsExcept(UUID excluded) {
        Map<UUID, JobLeaseRow> rows = new HashMap<>();
        jdbcTemplate.query(
                """
                SELECT id, status, accepted_at, retry_count, error_code, error_message, dispatch_inflight,
                       scheduler_lease_until, scheduler_lease_owner, scheduler_lease_task, scheduler_lease_token,
                       updated_at
                FROM analysis_jobs
                WHERE id <> ?
                """,
                rs -> {
                    UUID id = rs.getObject("id", UUID.class);
                    rows.put(id, new JobLeaseRow(
                            rs.getString("status"),
                            toLocal(rs.getTimestamp("accepted_at")),
                            rs.getInt("retry_count"),
                            rs.getString("error_code"),
                            rs.getString("error_message"),
                            rs.getBoolean("dispatch_inflight"),
                            toLocal(rs.getTimestamp("scheduler_lease_until")),
                            rs.getString("scheduler_lease_owner"),
                            rs.getString("scheduler_lease_task"),
                            rs.getString("scheduler_lease_token"),
                            toLocal(rs.getTimestamp("updated_at"))
                    ));
                },
                excluded
        );
        return rows;
    }

    private void restoreForeignRows() {
        if (foreignBefore == null) {
            return;
        }
        for (Map.Entry<UUID, JobLeaseRow> entry : foreignBefore.entrySet()) {
            JobLeaseRow current = readRow(entry.getKey());
            if (current == null || current.same(entry.getValue())) {
                continue;
            }
            writeRow(entry.getKey(), entry.getValue());
        }
    }

    private void restoreProtectedJob() {
        if (protectedBefore == null) {
            return;
        }
        JobLeaseRow current = readRow(PROTECTED_JOB_ID);
        if (current == null || current.same(protectedBefore)) {
            return;
        }
        writeRow(PROTECTED_JOB_ID, protectedBefore);
    }

    private void writeRow(UUID id, JobLeaseRow row) {
        jdbcTemplate.update(
                """
                UPDATE analysis_jobs
                SET status = ?, accepted_at = ?, retry_count = ?, error_code = ?, error_message = ?,
                    dispatch_inflight = ?, scheduler_lease_until = ?, scheduler_lease_owner = ?,
                    scheduler_lease_task = ?, scheduler_lease_token = ?, updated_at = ?
                WHERE id = ?
                """,
                row.status,
                row.acceptedAt == null ? null : Timestamp.valueOf(row.acceptedAt),
                row.retryCount,
                row.errorCode,
                row.errorMessage,
                row.inflight,
                row.leaseUntil == null ? null : Timestamp.valueOf(row.leaseUntil),
                row.owner,
                row.task,
                row.token,
                row.updatedAt == null ? null : Timestamp.valueOf(row.updatedAt),
                id
        );
    }

    private LocalDateTime toLocal(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toLocalDateTime();
    }

    private TransactionTemplate writeTransaction() {
        return new TransactionTemplate(transactionManager);
    }

    private TransactionTemplate newTransaction() {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return template;
    }

    private TransactionTemplate readTransaction() {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setReadOnly(true);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return template;
    }

    private static final class JobLeaseRow {
        private final String status;
        private final LocalDateTime acceptedAt;
        private final int retryCount;
        private final String errorCode;
        private final String errorMessage;
        private final boolean inflight;
        private final LocalDateTime leaseUntil;
        private final String owner;
        private final String task;
        private final String token;
        private final LocalDateTime updatedAt;

        private JobLeaseRow(
                String status,
                LocalDateTime acceptedAt,
                int retryCount,
                String errorCode,
                String errorMessage,
                boolean inflight,
                LocalDateTime leaseUntil,
                String owner,
                String task,
                String token,
                LocalDateTime updatedAt
        ) {
            this.status = status;
            this.acceptedAt = acceptedAt;
            this.retryCount = retryCount;
            this.errorCode = errorCode;
            this.errorMessage = errorMessage;
            this.inflight = inflight;
            this.leaseUntil = leaseUntil;
            this.owner = owner;
            this.task = task;
            this.token = token;
            this.updatedAt = updatedAt;
        }

        private boolean same(JobLeaseRow other) {
            return java.util.Objects.equals(status, other.status)
                    && java.util.Objects.equals(acceptedAt, other.acceptedAt)
                    && retryCount == other.retryCount
                    && java.util.Objects.equals(errorCode, other.errorCode)
                    && java.util.Objects.equals(errorMessage, other.errorMessage)
                    && inflight == other.inflight
                    && java.util.Objects.equals(leaseUntil, other.leaseUntil)
                    && java.util.Objects.equals(owner, other.owner)
                    && java.util.Objects.equals(task, other.task)
                    && java.util.Objects.equals(token, other.token)
                    && java.util.Objects.equals(updatedAt, other.updatedAt);
        }
    }
}
