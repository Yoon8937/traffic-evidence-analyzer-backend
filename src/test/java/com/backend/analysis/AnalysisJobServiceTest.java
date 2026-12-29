package com.backend.analysis;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.lang.reflect.Field;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.util.function.Consumer;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AnalysisJobServiceTest {

    private static final String OBJECT_KEY = "videos/key.MOV";

    @Mock
    private AnalysisJobRepository analysisJobRepository;
    @Mock
    private FastApiAnalysisClient fastApiAnalysisClient;
    @Mock
    private AnalysisResultPersistService analysisResultPersistService;
    @Mock
    private AnalysisJobClaimService analysisJobClaimService;

    private AnalysisJobService analysisJobService;

    @BeforeEach
    void setUp() {
        analysisJobService = new AnalysisJobService(
                analysisJobRepository,
                fastApiAnalysisClient,
                analysisResultPersistService,
                analysisJobClaimService,
                60
        );
        lenient().when(analysisJobRepository.save(any(AnalysisJob.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        lenient().when(analysisJobClaimService.isDispatchInFlight(any()))
                .thenReturn(false);
        lenient().when(analysisJobClaimService.reserveDispatchAttempt(any(), anyInt()))
                .thenReturn(true);
        lenient().when(analysisJobClaimService.claimUploadDispatch(any(), anyInt(), any()))
                .thenAnswer(invocation -> new SchedulerLease(
                        invocation.getArgument(0),
                        invocation.getArgument(2),
                        AnalysisJob.SCHEDULER_TASK_DISPATCH,
                        "upload-token"
                ));
        lenient().when(analysisJobClaimService.applyIfLeaseHeld(any(), any(), any(Boolean.class)))
                .thenAnswer(invocation -> {
                    Consumer<AnalysisJob> work = invocation.getArgument(1);
                    if (work == null) {
                        return false;
                    }
                    AnalysisJob captured = capturedJob(work);
                    if (captured == null) {
                        return false;
                    }
                    work.accept(captured);
                    return true;
                });
    }

    @Test
    void dispatch_accepted_savesAcceptedAtAndStaysPending() {
        AnalysisJob job = AnalysisJob.pendingJob(UUID.randomUUID());
        when(fastApiAnalysisClient.submit(job.getId(), job.getVideoId(), OBJECT_KEY))
                .thenReturn(accepted(LocalDateTime.of(2026, 11, 19, 4, 20)));

        analysisJobService.dispatchToFastApi(job, OBJECT_KEY);

        assertEquals(AnalysisJob.STATUS_PENDING, job.getStatus());
        assertEquals(LocalDateTime.of(2026, 11, 19, 4, 20), job.getAcceptedAt());
        assertNull(job.getErrorCode());
        assertNull(job.getStartedAt());
        assertNull(job.getFinishedAt());
        assertEquals(Integer.valueOf(0), job.getRetryCount());
    }

    @Test
    void dispatch_processing_doesNotOverwriteAcceptedAt() {
        AnalysisJob job = AnalysisJob.pendingJob(UUID.randomUUID());
        LocalDateTime existing = LocalDateTime.of(2026, 11, 19, 4, 20);
        when(fastApiAnalysisClient.submit(job.getId(), job.getVideoId(), OBJECT_KEY))
                .thenReturn(accepted(existing));

        analysisJobService.dispatchToFastApi(job, OBJECT_KEY);
        analysisJobService.dispatchToFastApi(job, OBJECT_KEY);

        assertEquals(existing, job.getAcceptedAt());
        assertEquals(AnalysisJob.STATUS_PENDING, job.getStatus());
        verify(fastApiAnalysisClient, times(1)).submit(job.getId(), job.getVideoId(), OBJECT_KEY);
    }

    @Test
    void dispatch_processing202StaysPendingAndIsRecoveryTarget() {
        AnalysisJob job = AnalysisJob.pendingJob(UUID.randomUUID());
        job.setErrorCode(FastApiAcceptanceResult.ERROR_QUEUE_FULL);
        job.setErrorMessage("Too many in-progress jobs");
        FastApiAcceptanceResult result = remoteExists("PROCESSING");
        result.setAcceptedAt(LocalDateTime.of(2026, 11, 20, 1, 0));
        when(fastApiAnalysisClient.submit(job.getId(), job.getVideoId(), OBJECT_KEY)).thenReturn(result);

        analysisJobService.dispatchToFastApi(job, OBJECT_KEY);
        analysisJobService.dispatchToFastApi(job, OBJECT_KEY);

        assertEquals(AnalysisJob.STATUS_PENDING, job.getStatus());
        assertEquals(LocalDateTime.of(2026, 11, 20, 1, 0), job.getAcceptedAt());
        assertNull(job.getErrorCode());
        assertNull(job.getErrorMessage());
        assertNull(job.getStartedAt());
        assertNull(job.getFinishedAt());
        assertTrue(isRecoveryTarget(job));
        verify(fastApiAnalysisClient, times(1)).submit(job.getId(), job.getVideoId(), OBJECT_KEY);
        verify(fastApiAnalysisClient, never()).getJobStatus(any());
    }

    @Test
    void dispatch_completedWithoutResultFieldsFetchesOnceAndDoesNotInsert() {
        AnalysisJob job = AnalysisJob.pendingJob(UUID.randomUUID());
        FastApiAcceptanceResult result = remoteExists("COMPLETED");
        result.setAcceptedAt(LocalDateTime.of(2026, 11, 20, 1, 0));
        when(fastApiAnalysisClient.submit(job.getId(), job.getVideoId(), OBJECT_KEY)).thenReturn(result);

        analysisJobService.dispatchToFastApi(job, OBJECT_KEY);

        assertEquals(AnalysisJob.STATUS_PENDING, job.getStatus());
        assertNull(job.getErrorCode());
        assertEquals(LocalDateTime.of(2026, 11, 20, 1, 0), job.getAcceptedAt());
        assertNull(job.getStartedAt());
        verify(fastApiAnalysisClient, times(1)).getJobStatus(job.getId());
        verify(analysisResultPersistService, never()).persistFromGet(any(), any());
        verify(fastApiAnalysisClient, times(1)).submit(job.getId(), job.getVideoId(), OBJECT_KEY);
    }

    @Test
    void dispatch_completedGetUsesExistingPersistPath() {
        AnalysisJob job = AnalysisJob.pendingJob(UUID.randomUUID());
        FastApiAcceptanceResult result = remoteExists("COMPLETED");
        when(fastApiAnalysisClient.submit(job.getId(), job.getVideoId(), OBJECT_KEY)).thenReturn(result);
        FastApiJobStatusResponse fetched = remoteStatus("COMPLETED");
        when(fastApiAnalysisClient.getJobStatus(job.getId())).thenReturn(fetched);

        analysisJobService.dispatchToFastApi(job, OBJECT_KEY);

        verify(analysisResultPersistService).persistFromGet(job.getId(), fetched);
        assertNull(job.getErrorCode());
        verify(fastApiAnalysisClient, times(1)).submit(job.getId(), job.getVideoId(), OBJECT_KEY);
    }

    @Test
    void dispatch_failedBodyStaysPendingUntilGet() {
        AnalysisJob job = AnalysisJob.pendingJob(UUID.randomUUID());
        job.setErrorCode(FastApiAcceptanceResult.ERROR_SERVER);
        FastApiAcceptanceResult result = remoteExists("FAILED");
        result.setAcceptedAt(LocalDateTime.of(2026, 11, 20, 1, 0));
        when(fastApiAnalysisClient.submit(job.getId(), job.getVideoId(), OBJECT_KEY)).thenReturn(result);

        analysisJobService.dispatchToFastApi(job, OBJECT_KEY);

        assertEquals(AnalysisJob.STATUS_PENDING, job.getStatus());
        assertNull(job.getErrorCode());
        assertEquals(LocalDateTime.of(2026, 11, 20, 1, 0), job.getAcceptedAt());
        assertNull(job.getStartedAt());
        assertTrue(isRecoveryTarget(job));
        verify(fastApiAnalysisClient, times(1)).getJobStatus(job.getId());
        verify(fastApiAnalysisClient, times(1)).submit(job.getId(), job.getVideoId(), OBJECT_KEY);
    }

    @Test
    void dispatch_failedGetAppliesRemoteError() {
        AnalysisJob job = AnalysisJob.pendingJob(UUID.randomUUID());
        FastApiAcceptanceResult result = remoteExists("FAILED");
        result.setAcceptedAt(LocalDateTime.of(2026, 11, 20, 1, 0));
        when(fastApiAnalysisClient.submit(job.getId(), job.getVideoId(), OBJECT_KEY)).thenReturn(result);
        FastApiJobStatusResponse fetched = remoteStatus("FAILED");
        fetched.setErrorCode("ANALYSIS_FAILED");
        fetched.setErrorMessage("detector crashed");
        when(fastApiAnalysisClient.getJobStatus(job.getId())).thenReturn(fetched);

        analysisJobService.dispatchToFastApi(job, OBJECT_KEY);

        assertEquals(AnalysisJob.STATUS_FAILED, job.getStatus());
        assertEquals("ANALYSIS_FAILED", job.getErrorCode());
        assertEquals("detector crashed", job.getErrorMessage());
        verify(fastApiAnalysisClient, times(1)).getJobStatus(job.getId());
    }

    @Test
    void dispatch_completedGetFailureLeavesPendingForRecovery() {
        AnalysisJob job = AnalysisJob.pendingJob(UUID.randomUUID());
        FastApiAcceptanceResult result = remoteExists("COMPLETED");
        result.setAcceptedAt(LocalDateTime.of(2026, 11, 20, 2, 0));
        when(fastApiAnalysisClient.submit(job.getId(), job.getVideoId(), OBJECT_KEY)).thenReturn(result);
        when(fastApiAnalysisClient.getJobStatus(job.getId())).thenThrow(new IllegalStateException("dropped"));

        analysisJobService.dispatchToFastApi(job, OBJECT_KEY);

        assertEquals(AnalysisJob.STATUS_PENDING, job.getStatus());
        assertEquals(LocalDateTime.of(2026, 11, 20, 2, 0), job.getAcceptedAt());
        assertNull(job.getErrorCode());
        assertTrue(isRecoveryTarget(job));
        verify(analysisResultPersistService, never()).persistFromGet(any(), any());
    }

    @Test
    void dispatch_acceptedDoesNotRegressProcessingCompletedOrFailed() {
        assertAcceptedDoesNotRegress(AnalysisJob.STATUS_PROCESSING, "CALLBACK");
        assertAcceptedDoesNotRegress(AnalysisJob.STATUS_COMPLETED, "DONE");
        assertAcceptedDoesNotRegress(AnalysisJob.STATUS_FAILED, "ANALYSIS_FAILED");
    }

    @Test
    void dispatch_processingDoesNotRegressCompleted() {
        AnalysisJob job = AnalysisJob.pendingJob(UUID.randomUUID());
        when(fastApiAnalysisClient.submit(job.getId(), job.getVideoId(), OBJECT_KEY))
                .thenReturn(remoteExists("PROCESSING"));
        when(analysisJobClaimService.applyIfLeaseHeld(any(), any(), eq(true))).thenAnswer(invocation -> {
            job.setStatus(AnalysisJob.STATUS_COMPLETED);
            job.setErrorCode("DONE");
            Consumer<AnalysisJob> work = invocation.getArgument(1);
            work.accept(job);
            return true;
        });

        analysisJobService.dispatchToFastApi(job, OBJECT_KEY);

        assertEquals(AnalysisJob.STATUS_COMPLETED, job.getStatus());
        assertEquals("DONE", job.getErrorCode());
    }

    @Test
    void dispatch_queueFull_retriesSameJobIdAfterDelay() {
        assertNonCountingStaysPending(retryable(
                FastApiAcceptanceResult.OUTCOME_SERVER_ERROR,
                FastApiAcceptanceResult.ERROR_QUEUE_FULL,
                "Too many in-progress jobs"
        ));
    }

    @Test
    void dispatch_workerUnavailable_retriesSameJobIdAfterDelay() {
        assertNonCountingStaysPending(retryable(
                FastApiAcceptanceResult.OUTCOME_SERVER_ERROR,
                FastApiAcceptanceResult.ERROR_WORKER_UNAVAILABLE,
                "Analysis worker unavailable"
        ));
    }

    @Test
    void dispatch_retryCountIncrementsOnEachResendAndCapFails() {
        AnalysisJob job = AnalysisJob.pendingJob(UUID.randomUUID());
        when(fastApiAnalysisClient.submit(job.getId(), job.getVideoId(), OBJECT_KEY))
                .thenReturn(retryable(
                        FastApiAcceptanceResult.OUTCOME_SERVER_ERROR,
                        FastApiAcceptanceResult.ERROR_SERVER,
                        "FastAPI returned HTTP 500"
                ));

        analysisJobService.dispatchToFastApi(job, OBJECT_KEY);
        assertEquals(Integer.valueOf(0), job.getRetryCount());
        assertEquals(AnalysisJob.STATUS_PENDING, job.getStatus());

        job.setUpdatedAt(LocalDateTime.now());
        analysisJobService.dispatchToFastApi(job, OBJECT_KEY);
        assertEquals(Integer.valueOf(0), job.getRetryCount());

        job.setUpdatedAt(LocalDateTime.now().minusSeconds(2));
        analysisJobService.dispatchToFastApi(job, OBJECT_KEY);
        assertEquals(Integer.valueOf(1), job.getRetryCount());
        assertEquals(AnalysisJob.STATUS_PENDING, job.getStatus());
        assertNull(job.getAcceptedAt());

        job.setUpdatedAt(LocalDateTime.now().minusSeconds(3));
        analysisJobService.dispatchToFastApi(job, OBJECT_KEY);

        assertEquals(Integer.valueOf(2), job.getRetryCount());
        assertEquals(AnalysisJob.STATUS_FAILED, job.getStatus());
        assertEquals(AnalysisJob.ERROR_DISPATCH_RETRY_EXHAUSTED, job.getErrorCode());
        assertNull(job.getAcceptedAt());
        verify(fastApiAnalysisClient, times(3)).submit(job.getId(), job.getVideoId(), OBJECT_KEY);
    }

    @Test
    void dispatch_clientErrorsAreNotRetried() {
        AnalysisJob badRequest = AnalysisJob.pendingJob(UUID.randomUUID());
        when(fastApiAnalysisClient.submit(badRequest.getId(), badRequest.getVideoId(), OBJECT_KEY))
                .thenReturn(clientError(400));
        analysisJobService.dispatchToFastApi(badRequest, OBJECT_KEY);
        analysisJobService.dispatchToFastApi(badRequest, OBJECT_KEY);

        AnalysisJob unauthorized = AnalysisJob.pendingJob(UUID.randomUUID());
        when(fastApiAnalysisClient.submit(unauthorized.getId(), unauthorized.getVideoId(), OBJECT_KEY))
                .thenReturn(clientError(401));
        analysisJobService.dispatchToFastApi(unauthorized, OBJECT_KEY);
        analysisJobService.dispatchToFastApi(unauthorized, OBJECT_KEY);

        AnalysisJob unprocessable = AnalysisJob.pendingJob(UUID.randomUUID());
        when(fastApiAnalysisClient.submit(unprocessable.getId(), unprocessable.getVideoId(), OBJECT_KEY))
                .thenReturn(clientError(422));
        analysisJobService.dispatchToFastApi(unprocessable, OBJECT_KEY);
        analysisJobService.dispatchToFastApi(unprocessable, OBJECT_KEY);

        assertEquals(AnalysisJob.STATUS_FAILED, badRequest.getStatus());
        assertEquals(AnalysisJob.STATUS_FAILED, unauthorized.getStatus());
        assertEquals(AnalysisJob.STATUS_FAILED, unprocessable.getStatus());
        assertEquals(Integer.valueOf(0), badRequest.getRetryCount());
        assertEquals(Integer.valueOf(0), unauthorized.getRetryCount());
        assertEquals(Integer.valueOf(0), unprocessable.getRetryCount());
        assertNull(badRequest.getAcceptedAt());
        verify(fastApiAnalysisClient, times(1)).submit(badRequest.getId(), badRequest.getVideoId(), OBJECT_KEY);
        verify(fastApiAnalysisClient, times(1)).submit(unauthorized.getId(), unauthorized.getVideoId(), OBJECT_KEY);
        verify(fastApiAnalysisClient, times(1)).submit(unprocessable.getId(), unprocessable.getVideoId(), OBJECT_KEY);
    }

    @Test
    void dispatch_conflictIsNotAcceptance() {
        AnalysisJob job = AnalysisJob.pendingJob(UUID.randomUUID());
        FastApiAcceptanceResult result = clientError(409);
        when(fastApiAnalysisClient.submit(job.getId(), job.getVideoId(), OBJECT_KEY)).thenReturn(result);

        analysisJobService.dispatchToFastApi(job, OBJECT_KEY);

        assertEquals(AnalysisJob.STATUS_FAILED, job.getStatus());
        assertNull(job.getAcceptedAt());
        assertEquals(FastApiAcceptanceResult.ERROR_CLIENT, job.getErrorCode());
    }

    @Test
    void dispatch_serverTimeoutAndConnectionFailureAreRetried() {
        assertRetryKeepsJobId(retryable(
                FastApiAcceptanceResult.OUTCOME_SERVER_ERROR,
                FastApiAcceptanceResult.ERROR_SERVER,
                "FastAPI returned HTTP 500"
        ));
        assertNonCountingStaysPending(retryable(
                FastApiAcceptanceResult.OUTCOME_TIMEOUT,
                FastApiAcceptanceResult.ERROR_TIMEOUT,
                "FastAPI request timed out"
        ));
        assertNonCountingStaysPending(retryable(
                FastApiAcceptanceResult.OUTCOME_CONNECTION_FAILED,
                FastApiAcceptanceResult.ERROR_CONNECTION,
                "FastAPI connection failed"
        ));
    }

    @Test
    void dispatch_retryDoesNotOverwriteAcceptedAt() {
        AnalysisJob job = AnalysisJob.pendingJob(UUID.randomUUID());
        LocalDateTime acceptedAt = LocalDateTime.of(2026, 11, 19, 4, 20);
        job.setAcceptedAt(acceptedAt);
        job.setErrorCode(FastApiAcceptanceResult.ERROR_QUEUE_FULL);
        job.setRetryCount(1);
        job.setUpdatedAt(LocalDateTime.now().minusSeconds(5));

        analysisJobService.dispatchToFastApi(job, OBJECT_KEY);

        assertEquals(acceptedAt, job.getAcceptedAt());
        assertEquals(Integer.valueOf(1), job.getRetryCount());
        verify(fastApiAnalysisClient, never()).submit(any(), any(), any());
    }

    @Test
    void findJobsDueForRetry_usesSavedColumnsAndDelays() {
        LocalDateTime now = LocalDateTime.of(2026, 11, 23, 10, 0, 0);
        AnalysisJob job = AnalysisJob.pendingJob(UUID.randomUUID());
        when(analysisJobRepository.findPendingRetriesDue(
                any(),
                anyInt(),
                any(),
                any(),
                any()
        )).thenReturn(List.of(job));

        List<AnalysisJob> due = analysisJobService.findJobsDueForRetry(now);

        assertEquals(1, due.size());
        assertSame(job, due.get(0));
        verify(analysisJobRepository).findPendingRetriesDue(
                eq(AnalysisJob.STATUS_PENDING),
                eq(AnalysisJob.MAX_DISPATCH_RESENDS),
                eq(AnalysisJobService.RETRYABLE_ERROR_CODES),
                eq(now.minusSeconds(1)),
                eq(now.minusSeconds(2))
        );
    }

    @Test
    void check_completed_persistsResultThroughSharedService() {
        AnalysisJob job = AnalysisJob.pendingJob(UUID.randomUUID());
        job.setErrorCode(AnalysisJob.ERROR_RECOVERY_NOT_IMPLEMENTED);
        FastApiJobStatusResponse response = remoteStatus("COMPLETED");
        response.setFinishedAt(LocalDateTime.of(2026, 11, 19, 5, 0));
        response.setIsValid(Boolean.TRUE);
        FastApiJobSummary summary = new FastApiJobSummary();
        summary.setFrames(4L);
        response.setSummary(summary);
        response.setEvents(java.util.List.of(new FastApiJobEvent()));
        when(fastApiAnalysisClient.getJobStatus(job.getId())).thenReturn(response);

        FastApiJobStatusResponse returned = analysisJobService.checkFastApiJobStatus(job);

        assertSame(response, returned);
        assertEquals(4L, returned.getSummary().getFrames());
        assertEquals(1, returned.getEvents().size());
        verify(analysisResultPersistService).persistFromGet(job.getId(), response);
        verify(fastApiAnalysisClient, never()).submit(any(), any(), any());
    }

    @Test
    void check_failed_marksSpringFailed() {
        AnalysisJob job = AnalysisJob.pendingJob(UUID.randomUUID());
        job.setErrorCode(AnalysisJob.ERROR_RECOVERY_NOT_IMPLEMENTED);
        FastApiJobStatusResponse response = remoteStatus("FAILED");
        response.setErrorCode("ANALYSIS_FAILED");
        response.setErrorMessage("detector crashed");
        response.setFinishedAt(LocalDateTime.of(2026, 11, 19, 6, 0));
        when(fastApiAnalysisClient.getJobStatus(job.getId())).thenReturn(response);

        analysisJobService.checkFastApiJobStatus(job);

        assertEquals(AnalysisJob.STATUS_FAILED, job.getStatus());
        assertEquals("ANALYSIS_FAILED", job.getErrorCode());
        assertEquals("detector crashed", job.getErrorMessage());
        assertEquals(LocalDateTime.of(2026, 11, 19, 6, 0), job.getFinishedAt());
    }

    @Test
    void check_failed_doesNotRegressCompletedJob() {
        AnalysisJob job = AnalysisJob.pendingJob(UUID.randomUUID());
        job.setStatus(AnalysisJob.STATUS_COMPLETED);
        job.setErrorCode("ALREADY_DONE");
        job.setFinishedAt(LocalDateTime.of(2026, 11, 18, 1, 0));
        FastApiJobStatusResponse response = remoteStatus("FAILED");
        response.setErrorCode("ANALYSIS_FAILED");
        response.setErrorMessage("late failure");
        response.setFinishedAt(LocalDateTime.of(2026, 11, 19, 6, 0));
        when(fastApiAnalysisClient.getJobStatus(job.getId())).thenReturn(response);

        analysisJobService.recoverJobStatus(job);

        assertEquals(AnalysisJob.STATUS_COMPLETED, job.getStatus());
        assertEquals("ALREADY_DONE", job.getErrorCode());
        assertEquals(LocalDateTime.of(2026, 11, 18, 1, 0), job.getFinishedAt());
    }

    @Test
    void check_processing_doesNotChangeStartedAtOrStatus() {
        AnalysisJob job = AnalysisJob.pendingJob(UUID.randomUUID());
        LocalDateTime startedAt = LocalDateTime.of(2026, 11, 19, 3, 0);
        job.setStartedAt(startedAt);
        job.setErrorCode(AnalysisJob.ERROR_RECOVERY_NOT_IMPLEMENTED);
        FastApiJobStatusResponse response = remoteStatus("PROCESSING");
        response.setStartedAt(LocalDateTime.of(2026, 11, 19, 4, 20));
        when(fastApiAnalysisClient.getJobStatus(job.getId())).thenReturn(response);

        FastApiJobStatusResponse returned = analysisJobService.checkFastApiJobStatus(job);

        assertEquals("PROCESSING", returned.getStatus());
        assertEquals(startedAt, job.getStartedAt());
        assertEquals(AnalysisJob.STATUS_PENDING, job.getStatus());
        assertEquals(AnalysisJob.ERROR_RECOVERY_NOT_IMPLEMENTED, job.getErrorCode());
    }

    @Test
    void check_notFound_doesNotPost() {
        AnalysisJob job = AnalysisJob.pendingJob(UUID.randomUUID());
        FastApiJobStatusResponse response = new FastApiJobStatusResponse();
        response.setOutcome(FastApiJobStatusResponse.OUTCOME_NOT_FOUND);
        response.setHttpStatus(404);
        response.setErrorCode("INVALID_REQUEST");
        response.setErrorMessage("Job not found");
        when(fastApiAnalysisClient.getJobStatus(job.getId())).thenReturn(response);

        analysisJobService.checkFastApiJobStatus(job);

        assertEquals(AnalysisJob.STATUS_PENDING, job.getStatus());
        assertEquals(AnalysisJob.ERROR_GET_NOT_FOUND, job.getErrorCode());
        assertEquals("GET recovery is still needed", job.getErrorMessage());
        verify(fastApiAnalysisClient, never()).submit(any(), any(), any());
    }

    @Test
    void check_notFoundTwiceStopsAutomaticRecovery() {
        AnalysisJob job = AnalysisJob.pendingJob(UUID.randomUUID());
        job.setErrorCode(AnalysisJob.ERROR_GET_NOT_FOUND);
        FastApiJobStatusResponse response = new FastApiJobStatusResponse();
        response.setOutcome(FastApiJobStatusResponse.OUTCOME_NOT_FOUND);
        response.setHttpStatus(404);
        when(fastApiAnalysisClient.getJobStatus(job.getId())).thenReturn(response);

        analysisJobService.checkFastApiJobStatus(job);

        assertEquals(AnalysisJob.STATUS_PENDING, job.getStatus());
        assertEquals(AnalysisJob.ERROR_GET_NOT_FOUND_EXHAUSTED, job.getErrorCode());
        verify(fastApiAnalysisClient, never()).submit(any(), any(), any());
    }

    @Test
    void recoverJobStatus_checksRecoveryNotImplementedWithGet() {
        AnalysisJob job = AnalysisJob.pendingJob(UUID.randomUUID());
        job.setErrorCode(AnalysisJob.ERROR_RECOVERY_NOT_IMPLEMENTED);
        when(analysisJobRepository.findJobsNeedingStatusRecovery(any(), any())).thenReturn(List.of(job));
        FastApiJobStatusResponse response = remoteStatus("PROCESSING");
        when(fastApiAnalysisClient.getJobStatus(job.getId())).thenReturn(response);

        java.util.List<FastApiJobStatusResponse> results = analysisJobService.recoverJobStatus();

        assertEquals(1, results.size());
        assertSame(response, results.get(0));
        assertTrue(AnalysisJobService.STATUS_RECOVERY_ERROR_CODES.contains(AnalysisJob.ERROR_RECOVERY_NOT_IMPLEMENTED));
        assertTrue(AnalysisJobService.STATUS_RECOVERY_ERROR_CODES.contains(FastApiAcceptanceResult.ERROR_RESPONSE_INVALID));
        verify(analysisJobRepository).findJobsNeedingStatusRecovery(
                eq(AnalysisJob.STATUS_PENDING),
                eq(AnalysisJobService.STATUS_RECOVERY_ERROR_CODES)
        );
        verify(fastApiAnalysisClient).getJobStatus(job.getId());
        verify(fastApiAnalysisClient, never()).submit(any(), any(), any());
        assertEquals(AnalysisJob.ERROR_RECOVERY_NOT_IMPLEMENTED, job.getErrorCode());
    }

    @Test
    void check_accepted_clearsRecoveryMarkerWhenAcceptedAtIsUsable() {
        AnalysisJob job = AnalysisJob.pendingJob(UUID.randomUUID());
        job.setErrorCode(AnalysisJob.ERROR_RECOVERY_NOT_IMPLEMENTED);
        FastApiJobStatusResponse response = remoteStatus("ACCEPTED");
        response.setAcceptedAt(LocalDateTime.of(2026, 11, 19, 4, 20));
        when(fastApiAnalysisClient.getJobStatus(job.getId())).thenReturn(response);

        analysisJobService.checkFastApiJobStatus(job);

        assertEquals(AnalysisJob.STATUS_PENDING, job.getStatus());
        assertEquals(LocalDateTime.of(2026, 11, 19, 4, 20), job.getAcceptedAt());
        assertNull(job.getErrorCode());
        assertNull(job.getStartedAt());
    }

    @Test
    void check_acceptedWithoutTime_keepsRecoveryMarker() {
        AnalysisJob job = AnalysisJob.pendingJob(UUID.randomUUID());
        job.setErrorCode(FastApiAcceptanceResult.ERROR_RESPONSE_INVALID);
        FastApiJobStatusResponse response = remoteStatus("ACCEPTED");
        when(fastApiAnalysisClient.getJobStatus(job.getId())).thenReturn(response);

        analysisJobService.checkFastApiJobStatus(job);

        assertNull(job.getAcceptedAt());
        assertEquals(FastApiAcceptanceResult.ERROR_RESPONSE_INVALID, job.getErrorCode());
        assertEquals(AnalysisJob.STATUS_PENDING, job.getStatus());
    }

    @Test
    void processingTimeoutMarksFailedUnlessCompleted() {
        AnalysisJob job = AnalysisJob.pendingJob(UUID.randomUUID());
        job.setStatus(AnalysisJob.STATUS_PROCESSING);
        when(analysisJobClaimService.applyWithoutLease(eq(job.getId()), any(), eq(false))).thenAnswer(invocation -> {
            Consumer<AnalysisJob> writer = invocation.getArgument(1);
            writer.accept(job);
            return true;
        });
        analysisJobService.markProcessingTimeout(job);
        assertEquals(AnalysisJob.STATUS_FAILED, job.getStatus());
        assertEquals(AnalysisJob.ERROR_PROCESSING_TIMEOUT, job.getErrorCode());
    }

    @Test
    void processingTimeoutDoesNotChangeCompletedJob() {
        AnalysisJob job = AnalysisJob.pendingJob(UUID.randomUUID());
        job.setStatus(AnalysisJob.STATUS_COMPLETED);
        when(analysisJobClaimService.applyWithoutLease(eq(job.getId()), any(), eq(false))).thenAnswer(invocation -> {
            Consumer<AnalysisJob> writer = invocation.getArgument(1);
            writer.accept(job);
            return true;
        });
        analysisJobService.markProcessingTimeout(job);
        assertEquals(AnalysisJob.STATUS_COMPLETED, job.getStatus());
        verify(analysisJobRepository, never()).save(job);
    }

    @Test
    void dispatch_inFlightRetryCountTwoSendsHttpInsteadOfExhausting() {
        AnalysisJob job = AnalysisJob.pendingJob(UUID.randomUUID());
        job.setErrorCode(FastApiAcceptanceResult.ERROR_QUEUE_FULL);
        job.setRetryCount(2);
        job.setUpdatedAt(LocalDateTime.now());
        when(analysisJobClaimService.isDispatchInFlight(job.getId())).thenReturn(true);
        when(fastApiAnalysisClient.submit(job.getId(), job.getVideoId(), OBJECT_KEY))
                .thenReturn(accepted(LocalDateTime.of(2026, 11, 24, 5, 0)));

        analysisJobService.dispatchToFastApi(job, OBJECT_KEY);

        assertEquals(AnalysisJob.STATUS_PENDING, job.getStatus());
        assertEquals(LocalDateTime.of(2026, 11, 24, 5, 0), job.getAcceptedAt());
        assertEquals(Integer.valueOf(2), job.getRetryCount());
        verify(fastApiAnalysisClient).submit(job.getId(), job.getVideoId(), OBJECT_KEY);
        verify(analysisJobClaimService).applyIfLeaseHeld(any(), any(), eq(true));
        verify(analysisJobClaimService).releaseLease(any());
    }

    @Test
    void dispatch_retryCountTwoWithoutInFlightExhaustsWithoutHttp() {
        AnalysisJob job = AnalysisJob.pendingJob(UUID.randomUUID());
        job.setErrorCode(FastApiAcceptanceResult.ERROR_SERVER);
        job.setRetryCount(2);
        job.setUpdatedAt(LocalDateTime.now());
        when(analysisJobClaimService.isDispatchInFlight(job.getId())).thenReturn(false);

        analysisJobService.dispatchToFastApi(job, OBJECT_KEY);

        assertEquals(AnalysisJob.STATUS_FAILED, job.getStatus());
        assertEquals(AnalysisJob.ERROR_DISPATCH_RETRY_EXHAUSTED, job.getErrorCode());
        verify(fastApiAnalysisClient, never()).submit(any(), any(), any());
    }

    @Test
    void dispatch_lostLeaseAfterHttpDoesNotSaveStaleJob() {
        AnalysisJob job = AnalysisJob.pendingJob(UUID.randomUUID());
        job.setErrorCode(FastApiAcceptanceResult.ERROR_SERVER);
        job.setRetryCount(1);
        job.setUpdatedAt(LocalDateTime.now().minusSeconds(5));
        SchedulerLease lease = new SchedulerLease(
                job.getId(),
                "old-owner",
                AnalysisJob.SCHEDULER_TASK_DISPATCH,
                "token-old"
        );
        when(analysisJobClaimService.reserveDispatchAttempt(lease, 2)).thenReturn(true);
        when(fastApiAnalysisClient.submit(job.getId(), job.getVideoId(), OBJECT_KEY))
                .thenReturn(accepted(LocalDateTime.of(2026, 11, 24, 6, 0)));
        when(analysisJobClaimService.applyIfLeaseHeld(eq(lease), any(), eq(true))).thenReturn(false);

        analysisJobService.dispatchToFastApi(job, OBJECT_KEY, lease);

        verify(fastApiAnalysisClient).submit(job.getId(), job.getVideoId(), OBJECT_KEY);
        assertNull(job.getAcceptedAt());
        assertEquals(AnalysisJob.STATUS_PENDING, job.getStatus());
        verify(analysisJobRepository, never()).save(job);
    }

    @Test
    void processingTimeoutDoesNotOverwriteCompletedCommittedAfterGet() {
        AnalysisJob stale = AnalysisJob.pendingJob(UUID.randomUUID());
        stale.setStatus(AnalysisJob.STATUS_PROCESSING);
        AnalysisJob committed = AnalysisJob.pendingJob(stale.getVideoId());
        committed.setId(stale.getId());
        committed.setStatus(AnalysisJob.STATUS_COMPLETED);
        committed.setFinishedAt(LocalDateTime.of(2026, 11, 24, 7, 0));
        when(analysisJobClaimService.applyWithoutLease(eq(stale.getId()), any(), eq(false))).thenAnswer(invocation -> {
            Consumer<AnalysisJob> writer = invocation.getArgument(1);
            writer.accept(committed);
            return true;
        });

        analysisJobService.markProcessingTimeout(stale);

        assertEquals(AnalysisJob.STATUS_COMPLETED, stale.getStatus());
        assertEquals(LocalDateTime.of(2026, 11, 24, 7, 0), stale.getFinishedAt());
        verify(analysisJobRepository, never()).save(any(AnalysisJob.class));
    }

    @Test
    void processingTimeoutWithLeaseDoesNotOverwriteCompletedJob() {
        AnalysisJob stale = AnalysisJob.pendingJob(UUID.randomUUID());
        stale.setStatus(AnalysisJob.STATUS_PROCESSING);
        SchedulerLease lease = new SchedulerLease(
                stale.getId(),
                "timeout-owner",
                AnalysisJob.SCHEDULER_TASK_TIMEOUT,
                "token-timeout"
        );
        when(analysisJobClaimService.applyIfLeaseHeld(eq(lease), any(), eq(false))).thenAnswer(invocation -> {
            Consumer<AnalysisJob> writer = invocation.getArgument(1);
            AnalysisJob committed = AnalysisJob.pendingJob(stale.getVideoId());
            committed.setId(stale.getId());
            committed.setStatus(AnalysisJob.STATUS_COMPLETED);
            writer.accept(committed);
            return true;
        });

        analysisJobService.markProcessingTimeout(stale, lease);

        verify(analysisJobRepository, never()).save(any(AnalysisJob.class));
    }

    @Test
    void processingTimeoutDoesNotChangeAlreadyFailedJob() {
        AnalysisJob stale = AnalysisJob.pendingJob(UUID.randomUUID());
        stale.setStatus(AnalysisJob.STATUS_PROCESSING);
        AnalysisJob committed = AnalysisJob.pendingJob(stale.getVideoId());
        committed.setId(stale.getId());
        committed.setStatus(AnalysisJob.STATUS_FAILED);
        committed.setErrorCode("ANALYSIS_FAILED");
        when(analysisJobClaimService.applyWithoutLease(eq(stale.getId()), any(), eq(false))).thenAnswer(invocation -> {
            Consumer<AnalysisJob> writer = invocation.getArgument(1);
            writer.accept(committed);
            return true;
        });

        analysisJobService.markProcessingTimeout(stale);

        assertEquals(AnalysisJob.STATUS_FAILED, stale.getStatus());
        assertEquals("ANALYSIS_FAILED", stale.getErrorCode());
        verify(analysisJobRepository, never()).save(any(AnalysisJob.class));
    }

    @Test
    void timeoutNotFoundMarksProcessingJobFailed() {
        AnalysisJob job = AnalysisJob.pendingJob(UUID.randomUUID());
        job.setStatus(AnalysisJob.STATUS_PROCESSING);
        SchedulerLease lease = timeoutLease(job);
        when(analysisJobClaimService.applyIfLeaseHeld(eq(lease), any(), eq(false))).thenAnswer(invocation -> {
            Consumer<AnalysisJob> writer = invocation.getArgument(1);
            writer.accept(job);
            return true;
        });

        analysisJobService.markFastApiJobNotFound(job, lease);

        assertEquals(AnalysisJob.STATUS_FAILED, job.getStatus());
        assertEquals(AnalysisJob.ERROR_FASTAPI_JOB_NOT_FOUND, job.getErrorCode());
        assertNotNull(job.getFinishedAt());
        verify(analysisJobRepository).save(job);
    }

    @Test
    void timeoutNotFoundDoesNotChangeCompletedJob() {
        AnalysisJob committed = AnalysisJob.pendingJob(UUID.randomUUID());
        committed.setStatus(AnalysisJob.STATUS_COMPLETED);
        committed.setFinishedAt(LocalDateTime.of(2026, 12, 16, 5, 0));
        SchedulerLease lease = timeoutLease(committed);
        when(analysisJobClaimService.applyIfLeaseHeld(eq(lease), any(), eq(false))).thenAnswer(invocation -> {
            Consumer<AnalysisJob> writer = invocation.getArgument(1);
            writer.accept(committed);
            return true;
        });

        analysisJobService.markFastApiJobNotFound(committed, lease);

        assertEquals(AnalysisJob.STATUS_COMPLETED, committed.getStatus());
        assertEquals(LocalDateTime.of(2026, 12, 16, 5, 0), committed.getFinishedAt());
        assertNull(committed.getErrorCode());
        verify(analysisJobRepository, never()).save(any(AnalysisJob.class));
    }

    @Test
    void timeoutNotFoundDoesNotChangeFailedJob() {
        AnalysisJob committed = AnalysisJob.pendingJob(UUID.randomUUID());
        committed.setStatus(AnalysisJob.STATUS_FAILED);
        committed.setErrorCode("ANALYSIS_FAILED");
        committed.setFinishedAt(LocalDateTime.of(2026, 12, 16, 5, 30));
        SchedulerLease lease = timeoutLease(committed);
        when(analysisJobClaimService.applyIfLeaseHeld(eq(lease), any(), eq(false))).thenAnswer(invocation -> {
            Consumer<AnalysisJob> writer = invocation.getArgument(1);
            writer.accept(committed);
            return true;
        });

        analysisJobService.markFastApiJobNotFound(committed, lease);

        assertEquals(AnalysisJob.STATUS_FAILED, committed.getStatus());
        assertEquals("ANALYSIS_FAILED", committed.getErrorCode());
        assertEquals(LocalDateTime.of(2026, 12, 16, 5, 30), committed.getFinishedAt());
        verify(analysisJobRepository, never()).save(any(AnalysisJob.class));
    }

    private SchedulerLease timeoutLease(AnalysisJob job) {
        return new SchedulerLease(
                job.getId(),
                "timeout-owner",
                AnalysisJob.SCHEDULER_TASK_TIMEOUT,
                "token-timeout"
        );
    }

    @Test
    void dispatch_appliesHttpResultInsideTransactionAfterSubmit() throws Exception {
        AnalysisJob job = AnalysisJob.pendingJob(UUID.randomUUID());
        AnalysisJob locked = AnalysisJob.pendingJob(job.getVideoId());
        locked.setId(job.getId());
        when(fastApiAnalysisClient.submit(job.getId(), job.getVideoId(), OBJECT_KEY))
                .thenReturn(accepted(LocalDateTime.of(2026, 12, 6, 1, 0)));
        when(analysisJobClaimService.claimUploadDispatch(eq(job.getId()), eq(60), any()))
                .thenReturn(new SchedulerLease(
                        job.getId(),
                        AnalysisJobService.UPLOAD_LEASE_OWNER_PREFIX + "order",
                        AnalysisJob.SCHEDULER_TASK_DISPATCH,
                        "upload-token"
                ));
        when(analysisJobClaimService.applyIfLeaseHeld(any(), any(), eq(true))).thenAnswer(invocation -> {
            Consumer<AnalysisJob> writer = invocation.getArgument(1);
            writer.accept(locked);
            return true;
        });

        analysisJobService.dispatchToFastApi(job, OBJECT_KEY);

        InOrder order = inOrder(fastApiAnalysisClient, analysisJobClaimService);
        order.verify(analysisJobClaimService).claimUploadDispatch(eq(job.getId()), eq(60), any());
        order.verify(fastApiAnalysisClient).submit(job.getId(), job.getVideoId(), OBJECT_KEY);
        order.verify(analysisJobClaimService).applyIfLeaseHeld(any(), any(), eq(true));
        order.verify(analysisJobClaimService).releaseLease(any());
        assertEquals(LocalDateTime.of(2026, 12, 6, 1, 0), locked.getAcceptedAt());
        assertEquals(LocalDateTime.of(2026, 12, 6, 1, 0), job.getAcceptedAt());
        assertEquals(AnalysisJob.STATUS_PENDING, job.getStatus());
        verify(analysisJobRepository, never()).findByIdForUpdate(any());
        verify(analysisJobClaimService, never()).setDispatchInFlight(any(), eq(false));
        verify(analysisJobClaimService, never()).applyWithoutLease(any(), any(), any(Boolean.class));

        Transactional claimTransaction = AnalysisJobClaimService.class
                .getMethod("claimUploadDispatch", UUID.class, int.class, String.class)
                .getAnnotation(Transactional.class);
        assertNotNull(claimTransaction);
        assertEquals(Propagation.REQUIRES_NEW, claimTransaction.propagation());
        Transactional transaction = AnalysisJobClaimService.class
                .getMethod("applyWithoutLease", UUID.class, Consumer.class, boolean.class)
                .getAnnotation(Transactional.class);
        assertNotNull(transaction);
        assertFalse(transaction.readOnly());
        Transactional lockTransaction = AnalysisJobRepository.class
                .getMethod("findByIdForUpdate", UUID.class)
                .getAnnotation(Transactional.class);
        assertNotNull(lockTransaction);
        assertFalse(lockTransaction.readOnly());
    }

    @Test
    void check_transportFailure_doesNotChangeJob() {
        AnalysisJob job = AnalysisJob.pendingJob(UUID.randomUUID());
        job.setErrorCode(AnalysisJob.ERROR_RECOVERY_NOT_IMPLEMENTED);
        FastApiJobStatusResponse response = new FastApiJobStatusResponse();
        response.setOutcome(FastApiJobStatusResponse.OUTCOME_SERVER_ERROR);
        response.setHttpStatus(500);
        when(fastApiAnalysisClient.getJobStatus(job.getId())).thenReturn(response);

        analysisJobService.checkFastApiJobStatus(job);

        assertEquals(AnalysisJob.STATUS_PENDING, job.getStatus());
        assertEquals(AnalysisJob.ERROR_RECOVERY_NOT_IMPLEMENTED, job.getErrorCode());
        verify(analysisJobRepository, never()).save(any());
    }

    private FastApiJobStatusResponse remoteStatus(String status) {
        FastApiJobStatusResponse response = new FastApiJobStatusResponse();
        response.setOutcome(FastApiJobStatusResponse.OUTCOME_REMOTE);
        response.setHttpStatus(200);
        response.setStatus(status);
        return response;
    }

    private void assertNonCountingStaysPending(FastApiAcceptanceResult failure) {
        AnalysisJob job = AnalysisJob.pendingJob(UUID.randomUUID());
        when(fastApiAnalysisClient.submit(job.getId(), job.getVideoId(), OBJECT_KEY)).thenReturn(failure);

        analysisJobService.dispatchToFastApi(job, OBJECT_KEY);
        assertEquals(AnalysisJob.STATUS_PENDING, job.getStatus());
        assertEquals(failure.getErrorCode(), job.getErrorCode());
        assertEquals(Integer.valueOf(0), job.getRetryCount());
        assertNull(job.getAcceptedAt());

        job.setUpdatedAt(LocalDateTime.now());
        analysisJobService.dispatchToFastApi(job, OBJECT_KEY);
        assertEquals(Integer.valueOf(0), job.getRetryCount());

        job.setUpdatedAt(LocalDateTime.now().minusSeconds(2));
        analysisJobService.dispatchToFastApi(job, OBJECT_KEY);
        assertEquals(Integer.valueOf(0), job.getRetryCount());
        assertEquals(AnalysisJob.STATUS_PENDING, job.getStatus());
        assertEquals(failure.getErrorCode(), job.getErrorCode());

        job.setRetryCount(AnalysisJob.MAX_DISPATCH_RESENDS);
        job.setUpdatedAt(LocalDateTime.now().minusSeconds(3));
        analysisJobService.dispatchToFastApi(job, OBJECT_KEY);
        assertEquals(Integer.valueOf(AnalysisJob.MAX_DISPATCH_RESENDS), job.getRetryCount());
        assertEquals(AnalysisJob.STATUS_PENDING, job.getStatus());
        assertEquals(failure.getErrorCode(), job.getErrorCode());
        verify(fastApiAnalysisClient, times(3)).submit(job.getId(), job.getVideoId(), OBJECT_KEY);
    }

    private void assertAcceptedDoesNotRegress(String status, String errorCode) {
        AnalysisJob job = AnalysisJob.pendingJob(UUID.randomUUID());
        LocalDateTime incoming = LocalDateTime.of(2026, 11, 21, 8, 0);
        LocalDateTime existing = LocalDateTime.of(2026, 11, 21, 7, 0);
        when(fastApiAnalysisClient.submit(job.getId(), job.getVideoId(), OBJECT_KEY)).thenReturn(accepted(incoming));
        when(analysisJobClaimService.applyIfLeaseHeld(any(), any(), eq(true))).thenAnswer(invocation -> {
            job.setStatus(status);
            job.setErrorCode(errorCode);
            job.setErrorMessage("keep");
            job.setAcceptedAt(AnalysisJob.STATUS_PROCESSING.equals(status) ? null : existing);
            Consumer<AnalysisJob> work = invocation.getArgument(1);
            work.accept(job);
            return true;
        });

        analysisJobService.dispatchToFastApi(job, OBJECT_KEY);

        assertEquals(status, job.getStatus());
        assertEquals(errorCode, job.getErrorCode());
        assertEquals("keep", job.getErrorMessage());
        if (AnalysisJob.STATUS_PROCESSING.equals(status)) {
            assertNull(job.getAcceptedAt());
        } else {
            assertEquals(existing, job.getAcceptedAt());
        }
    }

    @Test
    void dispatch_lateFailureKeepsCallbackStatus() {
        assertLateFailureKeepsStatus(AnalysisJob.STATUS_PROCESSING, retryable(
                FastApiAcceptanceResult.OUTCOME_TIMEOUT,
                FastApiAcceptanceResult.ERROR_TIMEOUT,
                "FastAPI request timed out"
        ));
        assertLateFailureKeepsStatus(AnalysisJob.STATUS_COMPLETED, retryable(
                FastApiAcceptanceResult.OUTCOME_TIMEOUT,
                FastApiAcceptanceResult.ERROR_TIMEOUT,
                "FastAPI request timed out"
        ));
        assertLateFailureKeepsStatus(AnalysisJob.STATUS_PROCESSING, retryable(
                FastApiAcceptanceResult.OUTCOME_SERVER_ERROR,
                FastApiAcceptanceResult.ERROR_SERVER,
                "FastAPI returned HTTP 500"
        ));
        assertLateFailureKeepsStatus(AnalysisJob.STATUS_COMPLETED, retryable(
                FastApiAcceptanceResult.OUTCOME_SERVER_ERROR,
                FastApiAcceptanceResult.ERROR_SERVER,
                "FastAPI returned HTTP 502"
        ));
        assertLateFailureKeepsStatus(AnalysisJob.STATUS_PROCESSING, clientError(400));
        assertLateFailureKeepsStatus(AnalysisJob.STATUS_COMPLETED, clientError(422));
    }

    @Test
    void dispatch_connectionResetDoesNotIncrementRetryCount() throws Exception {
        AnalysisJob job = AnalysisJob.pendingJob(UUID.randomUUID());
        when(fastApiAnalysisClient.submit(job.getId(), job.getVideoId(), OBJECT_KEY))
                .thenThrow(new org.springframework.web.client.ResourceAccessException(
                        "I/O error on POST request",
                        new java.net.SocketException("Connection reset")
                ));

        analysisJobService.dispatchToFastApi(job, OBJECT_KEY);
        assertEquals(AnalysisJob.STATUS_PENDING, job.getStatus());
        assertEquals(FastApiAcceptanceResult.ERROR_CONNECTION, job.getErrorCode());
        assertEquals(Integer.valueOf(0), job.getRetryCount());

        job.setUpdatedAt(LocalDateTime.now().minusSeconds(2));
        analysisJobService.dispatchToFastApi(job, OBJECT_KEY);

        assertEquals(Integer.valueOf(0), job.getRetryCount());
        assertEquals(AnalysisJob.STATUS_PENDING, job.getStatus());
        assertEquals(FastApiAcceptanceResult.ERROR_CONNECTION, job.getErrorCode());
        verify(analysisJobClaimService, never()).reserveDispatchAttempt(any(), anyInt());
    }

    private void assertRetryKeepsJobId(FastApiAcceptanceResult failure) {
        AnalysisJob job = AnalysisJob.pendingJob(UUID.randomUUID());
        when(fastApiAnalysisClient.submit(job.getId(), job.getVideoId(), OBJECT_KEY)).thenReturn(failure);

        analysisJobService.dispatchToFastApi(job, OBJECT_KEY);
        assertEquals(AnalysisJob.STATUS_PENDING, job.getStatus());
        assertEquals(failure.getErrorCode(), job.getErrorCode());
        assertEquals(Integer.valueOf(0), job.getRetryCount());
        assertNull(job.getAcceptedAt());

        job.setUpdatedAt(LocalDateTime.now().minusSeconds(2));
        analysisJobService.dispatchToFastApi(job, OBJECT_KEY);

        assertEquals(Integer.valueOf(1), job.getRetryCount());
        assertEquals(AnalysisJob.STATUS_PENDING, job.getStatus());
        assertNull(job.getAcceptedAt());
        verify(fastApiAnalysisClient, times(2)).submit(job.getId(), job.getVideoId(), OBJECT_KEY);
    }

    private static AnalysisJob capturedJob(Consumer<AnalysisJob> work) {
        Class<?> type = work.getClass();
        while (type != null && type != Object.class) {
            for (Field field : type.getDeclaredFields()) {
                if (!AnalysisJob.class.isAssignableFrom(field.getType())) {
                    continue;
                }
                field.setAccessible(true);
                try {
                    Object value = field.get(work);
                    if (value instanceof AnalysisJob job) {
                        return job;
                    }
                } catch (IllegalAccessException e) {
                    throw new IllegalStateException(e);
                }
            }
            type = type.getSuperclass();
        }
        return null;
    }

    private void assertLateFailureKeepsStatus(String newerStatus, FastApiAcceptanceResult failure) {
        AnalysisJob job = AnalysisJob.pendingJob(UUID.randomUUID());
        when(fastApiAnalysisClient.submit(job.getId(), job.getVideoId(), OBJECT_KEY)).thenReturn(failure);
        when(analysisJobClaimService.applyIfLeaseHeld(any(), any(), eq(true))).thenAnswer(invocation -> {
            Consumer<AnalysisJob> work = invocation.getArgument(1);
            AnalysisJob locked = capturedJob(work);
            locked.setStatus(newerStatus);
            locked.setErrorCode("FROM_CALLBACK");
            locked.setErrorMessage("kept");
            locked.setRetryCount(4);
            work.accept(locked);
            return true;
        });

        analysisJobService.dispatchToFastApi(job, OBJECT_KEY);

        assertEquals(newerStatus, job.getStatus());
        assertEquals("FROM_CALLBACK", job.getErrorCode());
        assertEquals("kept", job.getErrorMessage());
        assertEquals(Integer.valueOf(4), job.getRetryCount());
        verify(analysisJobRepository, never()).save(job);
    }

    private boolean isRecoveryTarget(AnalysisJob job) {
        return AnalysisJob.STATUS_PENDING.equals(job.getStatus())
                && job.getAcceptedAt() != null
                && job.getErrorCode() == null;
    }

    private FastApiAcceptanceResult accepted(LocalDateTime acceptedAt) {
        FastApiAcceptanceResult result = new FastApiAcceptanceResult();
        result.setOutcome(FastApiAcceptanceResult.OUTCOME_ACCEPTED);
        result.setHttpStatus(202);
        result.setRemoteStatus("ACCEPTED");
        result.setAcceptedAt(acceptedAt);
        return result;
    }

    private FastApiAcceptanceResult remoteExists(String remoteStatus) {
        FastApiAcceptanceResult result = new FastApiAcceptanceResult();
        result.setOutcome(FastApiAcceptanceResult.OUTCOME_REMOTE_EXISTS);
        result.setHttpStatus(202);
        result.setRemoteStatus(remoteStatus);
        return result;
    }

    private FastApiAcceptanceResult retryable(String outcome, String errorCode, String message) {
        FastApiAcceptanceResult result = new FastApiAcceptanceResult();
        result.setOutcome(outcome);
        result.setHttpStatus(503);
        result.setErrorCode(errorCode);
        result.setErrorMessage(message);
        return result;
    }

    private FastApiAcceptanceResult clientError(int status) {
        FastApiAcceptanceResult result = new FastApiAcceptanceResult();
        result.setOutcome(FastApiAcceptanceResult.OUTCOME_CLIENT_ERROR);
        result.setHttpStatus(status);
        result.setErrorCode(FastApiAcceptanceResult.ERROR_CLIENT);
        result.setErrorMessage("FastAPI returned HTTP " + status);
        return result;
    }
}
