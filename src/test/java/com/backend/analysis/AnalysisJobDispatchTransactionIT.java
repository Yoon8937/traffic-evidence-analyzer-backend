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
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

@SpringBootTest
@TestPropertySource(properties = "app.analysis.scheduler.enabled=false")
class AnalysisJobDispatchTransactionIT {

    private static final UUID VIDEO_ID = UUID.fromString("30000000-0000-4000-8000-000000000001");
    private static final UUID JOB_ID = UUID.fromString("30000000-0000-4000-8000-000000000002");
    private static final String EMAIL = "dispatch-tx-it@example.com";
    private static final String OBJECT_KEY = "videos/dispatch-tx-it.MOV";
    private static final LocalDateTime ACCEPTED_AT = LocalDateTime.of(2026, 12, 6, 1, 0);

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

    @MockitoBean
    private FastApiAnalysisClient fastApiAnalysisClient;

    @BeforeEach
    void insertPendingJob() {
        deleteFixture();
        writeTransaction().executeWithoutResult(status -> {
            User user = userRepository.saveAndFlush(new User("dispatch_tx_it", EMAIL, "dispatch-tx-it-unused"));
            Video video = new Video();
            video.setId(VIDEO_ID);
            video.setUserId(user.getId());
            video.setOriginalFilename("dispatch-tx-it.MOV");
            video.setS3Key(OBJECT_KEY);
            video.setFileSize(1L);
            video.setContentType("video/quicktime");
            videoRepository.saveAndFlush(video);
            AnalysisJob job = AnalysisJob.pendingJob(VIDEO_ID);
            job.setId(JOB_ID);
            analysisJobRepository.saveAndFlush(job);
        });
    }

    @AfterEach
    void deleteFixture() {
        jdbcTemplate.update("DELETE FROM analysis_results WHERE analysis_job_id = ?", JOB_ID);
        jdbcTemplate.update("DELETE FROM analysis_jobs WHERE id = ?", JOB_ID);
        jdbcTemplate.update("DELETE FROM videos WHERE id = ?", VIDEO_ID);
        jdbcTemplate.update("DELETE FROM users WHERE email = ?", EMAIL);
    }

    @Test
    void dispatchCommitsAcceptedAtAfterHttpWithoutHoldingATransaction() {
        AtomicBoolean transactionDuringHttp = new AtomicBoolean(true);
        when(fastApiAnalysisClient.submit(JOB_ID, VIDEO_ID, OBJECT_KEY)).thenAnswer(invocation -> {
            transactionDuringHttp.set(TransactionSynchronizationManager.isActualTransactionActive());
            Integer locked = newTransaction().execute(status -> {
                jdbcTemplate.execute("SET LOCAL lock_timeout = '500ms'");
                return jdbcTemplate.queryForObject(
                        "SELECT 1 FROM analysis_jobs WHERE id = ? FOR UPDATE",
                        Integer.class,
                        JOB_ID
                );
            });
            assertEquals(Integer.valueOf(1), locked);
            assertNull(acceptedAtNow());
            FastApiAcceptanceResult result = new FastApiAcceptanceResult();
            result.setOutcome(FastApiAcceptanceResult.OUTCOME_ACCEPTED);
            result.setHttpStatus(202);
            result.setRemoteStatus("ACCEPTED");
            result.setAcceptedAt(ACCEPTED_AT);
            return result;
        });

        AnalysisJob job = readTransaction().execute(status -> analysisJobRepository.findById(JOB_ID).orElseThrow());
        analysisJobService.dispatchToFastApi(job, OBJECT_KEY);

        assertFalse(transactionDuringHttp.get());
        assertEquals(ACCEPTED_AT, acceptedAtNow());
        assertEquals(AnalysisJob.STATUS_PENDING, statusNow());
    }

    @Test
    void applyWithoutLeaseCommitsTheLockedUpdate() {
        AtomicBoolean sawWriteTransaction = new AtomicBoolean(false);
        boolean applied = analysisJobClaimService.applyWithoutLease(JOB_ID, current -> {
            sawWriteTransaction.set(TransactionSynchronizationManager.isActualTransactionActive()
                    && !TransactionSynchronizationManager.isCurrentTransactionReadOnly());
            current.setAcceptedAt(ACCEPTED_AT);
            analysisJobRepository.save(current);
        }, false);

        assertTrue(applied);
        assertTrue(sawWriteTransaction.get());
        assertEquals(ACCEPTED_AT, acceptedAtNow());
    }

    private LocalDateTime acceptedAtNow() {
        return readTransaction().execute(status ->
                analysisJobRepository.findById(JOB_ID).orElseThrow().getAcceptedAt());
    }

    private String statusNow() {
        return readTransaction().execute(status ->
                analysisJobRepository.findById(JOB_ID).orElseThrow().getStatus());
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
}
