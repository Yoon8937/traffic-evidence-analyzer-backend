package com.backend.analysis;

import com.backend.user.User;
import com.backend.user.UserRepository;
import com.backend.video.Video;
import com.backend.video.VideoRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest
@TestPropertySource(properties = "app.analysis.scheduler.enabled=false")
class ProcessingTimeoutClaimIT {

    private static final LocalDateTime UTC_NOW = LocalDateTime.of(2026, 6, 1, 12, 0);
    private static final LocalDateTime STARTED_BEFORE = UTC_NOW.minusMinutes(30);

    @Autowired
    private AnalysisJobClaimService claimService;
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

    private Connection existingRowLock;
    private UUID userVideoId;
    private String email;
    private UUID oneMinuteId;
    private UUID twentyNineMinuteId;
    private UUID thirtyMinuteId;
    private UUID completedId;
    private UUID failedId;

    @BeforeEach
    void insertJobs() throws Exception {
        lockExistingJobs();
        userVideoId = UUID.randomUUID();
        email = "timeout-clock-" + userVideoId + "@example.com";
        oneMinuteId = UUID.randomUUID();
        twentyNineMinuteId = UUID.randomUUID();
        thirtyMinuteId = UUID.randomUUID();
        completedId = UUID.randomUUID();
        failedId = UUID.randomUUID();
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            User user = userRepository.saveAndFlush(new User(
                    "tc" + userVideoId.toString().replace("-", "").substring(0, 16),
                    email,
                    "timeout-clock-it-unused"
            ));
            Video video = new Video();
            video.setId(userVideoId);
            video.setUserId(user.getId());
            video.setOriginalFilename("timeout-clock.MOV");
            video.setS3Key("videos/timeout-clock-" + userVideoId + ".MOV");
            video.setFileSize(1L);
            video.setContentType("video/quicktime");
            videoRepository.saveAndFlush(video);
            save(oneMinuteId);
            save(twentyNineMinuteId);
            save(thirtyMinuteId);
            save(completedId);
            save(failedId);
        });
        mark(oneMinuteId, AnalysisJob.STATUS_PROCESSING, UTC_NOW.minusMinutes(1), null);
        mark(twentyNineMinuteId, AnalysisJob.STATUS_PROCESSING, UTC_NOW.minusMinutes(29), null);
        mark(thirtyMinuteId, AnalysisJob.STATUS_PROCESSING, STARTED_BEFORE, null);
        mark(completedId, AnalysisJob.STATUS_COMPLETED, UTC_NOW.minusHours(2), null);
        mark(failedId, AnalysisJob.STATUS_FAILED, UTC_NOW.minusHours(2), "ANALYSIS_FAILED");
    }

    @AfterEach
    void deleteFixtures() {
        try {
            jdbcTemplate.update("DELETE FROM analysis_jobs WHERE video_id = ?", userVideoId);
            jdbcTemplate.update("DELETE FROM videos WHERE id = ?", userVideoId);
            jdbcTemplate.update("DELETE FROM users WHERE email = ?", email);
        } finally {
            unlockExistingJobs();
        }
    }

    @Test
    void claimUsesUtcStartedAtAndLeavesOtherStatuses() {
        List<ClaimedJob> claimed = claimService.claimTimeoutJobs(
                20,
                UTC_NOW,
                STARTED_BEFORE,
                60,
                "timeout-clock-it"
        );

        assertEquals(List.of(thirtyMinuteId), claimed.stream().map(row -> row.getJob().getId()).toList());
        assertEquals(AnalysisJob.STATUS_PROCESSING, statusOf(oneMinuteId));
        assertNull(leaseUntil(oneMinuteId));
        assertEquals(AnalysisJob.STATUS_PROCESSING, statusOf(twentyNineMinuteId));
        assertNull(leaseUntil(twentyNineMinuteId));
        assertEquals(AnalysisJob.STATUS_COMPLETED, statusOf(completedId));
        assertNull(leaseUntil(completedId));
        assertEquals(AnalysisJob.STATUS_FAILED, statusOf(failedId));
        assertEquals("ANALYSIS_FAILED", errorCodeOf(failedId));
        assertNull(leaseUntil(failedId));
        assertTrue(claimed.stream().noneMatch(row ->
                row.getJob().getId().equals(oneMinuteId)
                        || row.getJob().getId().equals(twentyNineMinuteId)
                        || row.getJob().getId().equals(completedId)
                        || row.getJob().getId().equals(failedId)));
    }

    private void save(UUID jobId) {
        AnalysisJob job = AnalysisJob.pendingJob(userVideoId);
        job.setId(jobId);
        analysisJobRepository.saveAndFlush(job);
    }

    private void mark(UUID jobId, String status, LocalDateTime startedAt, String errorCode) {
        jdbcTemplate.update(
                "UPDATE analysis_jobs SET status = ?, started_at = ?, error_code = ? WHERE id = ?",
                status,
                Timestamp.valueOf(startedAt),
                errorCode,
                jobId
        );
    }

    private String statusOf(UUID jobId) {
        return jdbcTemplate.queryForObject(
                "SELECT status FROM analysis_jobs WHERE id = ?",
                String.class,
                jobId
        );
    }

    private String errorCodeOf(UUID jobId) {
        return jdbcTemplate.queryForObject(
                "SELECT error_code FROM analysis_jobs WHERE id = ?",
                String.class,
                jobId
        );
    }

    private LocalDateTime leaseUntil(UUID jobId) {
        Timestamp timestamp = jdbcTemplate.queryForObject(
                "SELECT scheduler_lease_until FROM analysis_jobs WHERE id = ?",
                Timestamp.class,
                jobId
        );
        return timestamp == null ? null : timestamp.toLocalDateTime();
    }

    private void lockExistingJobs() throws Exception {
        existingRowLock = dataSource.getConnection();
        existingRowLock.setAutoCommit(false);
        try (PreparedStatement statement = existingRowLock.prepareStatement(
                "SELECT id FROM analysis_jobs FOR UPDATE"
        )) {
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    resultSet.getObject(1);
                }
            }
        }
    }

    private void unlockExistingJobs() {
        Connection connection = existingRowLock;
        existingRowLock = null;
        if (connection == null) {
            return;
        }
        try {
            connection.rollback();
        } catch (Exception ignored) {
            // The row locks end when the connection closes.
        } finally {
            try {
                connection.close();
            } catch (Exception ignored) {
                // Closing the guard connection drops the locks.
            }
        }
    }
}
