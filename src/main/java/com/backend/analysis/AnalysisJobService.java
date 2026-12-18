package com.backend.analysis;

import com.backend.video.Video;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

@Service
public class AnalysisJobService {

    private static final Logger log = LoggerFactory.getLogger(AnalysisJobService.class);

    public static final int FIRST_RETRY_DELAY_SECONDS = 1;
    public static final int SECOND_RETRY_DELAY_SECONDS = 2;

    public static final Set<String> RETRYABLE_ERROR_CODES = Set.of(
            FastApiAcceptanceResult.ERROR_QUEUE_FULL,
            FastApiAcceptanceResult.ERROR_WORKER_UNAVAILABLE,
            FastApiAcceptanceResult.ERROR_SERVER,
            FastApiAcceptanceResult.ERROR_TIMEOUT,
            FastApiAcceptanceResult.ERROR_CONNECTION,
            FastApiAcceptanceResult.ERROR_REQUEST_FAILED
    );

    /**
     * Stay PENDING and do not consume {@link AnalysisJob#MAX_DISPATCH_RESENDS}.
     * The scheduler stops the rest of the dispatch cycle when a submit returns one of these.
     */
    public static final Set<String> NON_COUNTING_DISPATCH_ERROR_CODES = Set.of(
            FastApiAcceptanceResult.ERROR_QUEUE_FULL,
            FastApiAcceptanceResult.ERROR_WORKER_UNAVAILABLE,
            FastApiAcceptanceResult.ERROR_CONNECTION,
            FastApiAcceptanceResult.ERROR_TIMEOUT
    );

    public static final Set<String> STATUS_RECOVERY_ERROR_CODES = Set.of(
            AnalysisJob.ERROR_RECOVERY_NOT_IMPLEMENTED,
            FastApiAcceptanceResult.ERROR_RESPONSE_INVALID,
            AnalysisJob.ERROR_GET_NOT_FOUND
    );

    private final AnalysisJobRepository analysisJobRepository;
    private final FastApiAnalysisClient fastApiAnalysisClient;
    private final AnalysisResultPersistService analysisResultPersistService;
    private final AnalysisJobClaimService analysisJobClaimService;
    private final int leaseSeconds;

    static final String UPLOAD_LEASE_OWNER_PREFIX = "upload:";

    public AnalysisJobService(
            AnalysisJobRepository analysisJobRepository,
            FastApiAnalysisClient fastApiAnalysisClient,
            AnalysisResultPersistService analysisResultPersistService,
            AnalysisJobClaimService analysisJobClaimService,
            @Value("${app.analysis.scheduler.lease-seconds:60}") int leaseSeconds
    ) {
        this.analysisJobRepository = analysisJobRepository;
        this.fastApiAnalysisClient = fastApiAnalysisClient;
        this.analysisResultPersistService = analysisResultPersistService;
        this.analysisJobClaimService = analysisJobClaimService;
        this.leaseSeconds = leaseSeconds;
    }

    public AnalysisJob newPendingJob(Video video) {
        return AnalysisJob.pendingJob(video.getId());
    }

    public List<AnalysisJob> findJobsDueForRetry(LocalDateTime now) {
        return analysisJobRepository.findPendingRetriesDue(
                AnalysisJob.STATUS_PENDING,
                AnalysisJob.MAX_DISPATCH_RESENDS,
                RETRYABLE_ERROR_CODES,
                now.minusSeconds(FIRST_RETRY_DELAY_SECONDS),
                now.minusSeconds(SECOND_RETRY_DELAY_SECONDS)
        );
    }

    public List<AnalysisJob> findJobsNeedingStatusRecovery() {
        return analysisJobRepository.findJobsNeedingStatusRecovery(
                AnalysisJob.STATUS_PENDING,
                STATUS_RECOVERY_ERROR_CODES
        );
    }

    public FastApiJobStatusResponse checkFastApiJobStatus(AnalysisJob job) {
        return recoverJobStatus(job);
    }

    public List<FastApiJobStatusResponse> recoverJobStatus() {
        List<FastApiJobStatusResponse> responses = new ArrayList<FastApiJobStatusResponse>();
        for (AnalysisJob job : findJobsNeedingStatusRecovery()) {
            responses.add(recoverJobStatus(job));
        }
        return responses;
    }

    public FastApiJobStatusResponse recoverJobStatus(AnalysisJob job) {
        return recoverJobStatus(job, null);
    }

    public FastApiJobStatusResponse recoverJobStatus(AnalysisJob job, SchedulerLease lease) {
        FastApiJobStatusResponse response = fastApiAnalysisClient.getJobStatus(job.getId());
        applyFetchedStatus(job, response, lease);
        return response;
    }

    public void applyFetchedStatus(AnalysisJob job, FastApiJobStatusResponse response) {
        applyFetchedStatus(job, response, null);
    }

    public void applyFetchedStatus(AnalysisJob job, FastApiJobStatusResponse response, SchedulerLease lease) {
        applyStatusResponse(job, response, lease);
    }

    public FastApiAcceptanceResult dispatchToFastApi(AnalysisJob job, String objectKey) {
        return dispatchToFastApi(job, objectKey, null);
    }

    public FastApiAcceptanceResult dispatchToFastApi(AnalysisJob job, String objectKey, SchedulerLease lease) {
        putJobContext(job);
        MDC.put("status", job.getStatus());
        SchedulerLease held = lease;
        boolean releaseClaim = false;
        try {
            if (job.getAcceptedAt() != null) {
                log.info("FastAPI dispatch skipped because the job is already accepted");
                return null;
            }
            if (isPastPending(job)) {
                return null;
            }
            if (job.getErrorCode() != null && !RETRYABLE_ERROR_CODES.contains(job.getErrorCode())) {
                log.warn("FastAPI dispatch skipped. GET recovery is not implemented");
                return null;
            }
            if (isAwaitingRetry(job)) {
                boolean inFlight = analysisJobClaimService.isDispatchInFlight(job.getId());
                int resends = resendCount(job);
                boolean nonCounting = isNonCounting(job.getErrorCode());
                if (!nonCounting && resends >= AnalysisJob.MAX_DISPATCH_RESENDS && !inFlight) {
                    writeJob(job, held, current -> markRetryExhausted(
                            current,
                            current.getErrorCode(),
                            current.getErrorMessage()
                    ), false);
                    return null;
                }
                if (!inFlight) {
                    if (!isRetryDue(job, resends)) {
                        log.info("FastAPI retry is waiting");
                        return null;
                    }
                    if (!nonCounting && !reserveRetryAttempt(job, held, resends + 1)) {
                        log.warn("FastAPI retry reserve skipped because scheduler lease is no longer held");
                        return null;
                    }
                } else {
                    log.info("FastAPI dispatch resumed after in-flight interruption");
                }
            } else if (lease != null
                    && job.getErrorCode() == null
                    && analysisJobClaimService.isDispatchInFlight(job.getId())) {
                int resends = resendCount(job);
                if (resends >= AnalysisJob.MAX_DISPATCH_RESENDS) {
                    writeJob(job, held, current -> markRetryExhausted(
                            current,
                            current.getErrorCode(),
                            current.getErrorMessage()
                    ), true);
                    return null;
                }
                if (!reserveRetryAttempt(job, held, resends + 1)) {
                    log.warn("FastAPI crash reclaim skipped because scheduler lease is no longer held");
                    return null;
                }
            }

            if (held == null) {
                held = analysisJobClaimService.claimUploadDispatch(
                        job.getId(),
                        leaseSeconds,
                        UPLOAD_LEASE_OWNER_PREFIX + UUID.randomUUID()
                );
                if (held == null) {
                    log.info("FastAPI dispatch skipped because the job lease was not claimed");
                    return null;
                }
                releaseClaim = true;
            }

            log.info("FastAPI analysis request started");
            // 동시 제출 상한은 이 submit 직전에 둔다. 업로드 경로와 나중 재시도 호출이 같은 지점을 지난다.
            FastApiAcceptanceResult result = fastApiAnalysisClient.submit(job.getId(), job.getVideoId(), objectKey);
            writeJob(job, held, current -> applyResult(current, result), true);
            fetchTerminalBody(job, result, held);
            return result;
        } catch (RuntimeException e) {
            MDC.put("error_type", e.getClass().getSimpleName());
            log.error("FastAPI request failed");
            SchedulerLease toWrite = held;
            FastApiAcceptanceResult failed = failureResult(e);
            writeJob(job, toWrite, current -> applyDispatchFailure(current, failed), true);
            return failed;
        } finally {
            try {
                if (releaseClaim) {
                    analysisJobClaimService.releaseLease(held);
                }
            } finally {
                clearJobContext();
            }
        }
    }

    public void markProcessingTimeout(AnalysisJob job) {
        markProcessingTimeout(job, null);
    }

    public void markProcessingTimeout(AnalysisJob job, SchedulerLease lease) {
        if (job == null || job.getId() == null) {
            return;
        }
        if (lease != null) {
            boolean applied = analysisJobClaimService.applyIfLeaseHeld(lease, this::markProcessingTimeoutLocked, false);
            if (!applied) {
                log.warn("processing timeout skipped because scheduler lease is no longer held");
            }
            return;
        }
        boolean applied = analysisJobClaimService.applyWithoutLease(job.getId(), fresh -> {
            markProcessingTimeoutLocked(fresh);
            copyJobState(fresh, job);
        }, false);
        if (!applied) {
            log.warn("processing timeout skipped because job row could not be locked");
        }
    }

    private void markProcessingTimeoutLocked(AnalysisJob job) {
        if (AnalysisJob.STATUS_COMPLETED.equals(job.getStatus())
                || AnalysisJob.STATUS_FAILED.equals(job.getStatus())) {
            log.warn("processing timeout skipped because job is already {}", job.getStatus());
            return;
        }
        if (!AnalysisJob.STATUS_PROCESSING.equals(job.getStatus())) {
            log.warn("processing timeout skipped because job status is {}", job.getStatus());
            return;
        }
        job.setStatus(AnalysisJob.STATUS_FAILED);
        job.setErrorCode(AnalysisJob.ERROR_PROCESSING_TIMEOUT);
        job.setErrorMessage("PROCESSING timeout exceeded while FastAPI still reported PROCESSING");
        job.setFinishedAt(LocalDateTime.now());
        job.setUpdatedAt(LocalDateTime.now());
        analysisJobRepository.save(job);
        log.warn("job marked FAILED after PROCESSING timeout");
    }

    public void markFastApiJobNotFound(AnalysisJob job, SchedulerLease lease) {
        if (job == null || job.getId() == null) {
            return;
        }
        if (lease != null) {
            boolean applied = analysisJobClaimService.applyIfLeaseHeld(lease, this::markFastApiJobNotFoundLocked, false);
            if (!applied) {
                log.warn("missing FastAPI job was not marked FAILED because scheduler lease is no longer held");
            }
            return;
        }
        boolean applied = analysisJobClaimService.applyWithoutLease(job.getId(), fresh -> {
            markFastApiJobNotFoundLocked(fresh);
            copyJobState(fresh, job);
        }, false);
        if (!applied) {
            log.warn("missing FastAPI job was not marked FAILED because job row could not be locked");
        }
    }

    private void markFastApiJobNotFoundLocked(AnalysisJob job) {
        if (AnalysisJob.STATUS_COMPLETED.equals(job.getStatus())
                || AnalysisJob.STATUS_FAILED.equals(job.getStatus())) {
            log.warn("missing FastAPI job was not marked FAILED because job is already {}", job.getStatus());
            return;
        }
        if (!AnalysisJob.STATUS_PROCESSING.equals(job.getStatus())) {
            log.warn("missing FastAPI job was not marked FAILED because job status is {}", job.getStatus());
            return;
        }
        job.setStatus(AnalysisJob.STATUS_FAILED);
        job.setErrorCode(AnalysisJob.ERROR_FASTAPI_JOB_NOT_FOUND);
        job.setErrorMessage("FastAPI job was not found while checking PROCESSING timeout");
        job.setFinishedAt(LocalDateTime.now());
        job.setUpdatedAt(LocalDateTime.now());
        analysisJobRepository.save(job);
        log.warn("job marked FAILED because FastAPI job was not found");
    }

    private boolean reserveRetryAttempt(AnalysisJob job, SchedulerLease lease, int retryCount) {
        if (lease != null) {
            boolean reserved = analysisJobClaimService.reserveDispatchAttempt(lease, retryCount);
            if (reserved) {
                job.setRetryCount(retryCount);
                job.setUpdatedAt(LocalDateTime.now());
            }
            return reserved;
        }
        job.setRetryCount(retryCount);
        job.setUpdatedAt(LocalDateTime.now());
        analysisJobRepository.save(job);
        analysisJobClaimService.setDispatchInFlight(job.getId(), true);
        return true;
    }

    private void writeJob(
            AnalysisJob job,
            SchedulerLease lease,
            Consumer<AnalysisJob> writer,
            boolean clearDispatchInFlight
    ) {
        if (lease == null) {
            boolean applied = analysisJobClaimService.applyWithoutLease(job.getId(), fresh -> {
                writer.accept(fresh);
                copyJobState(fresh, job);
            }, clearDispatchInFlight);
            if (!applied) {
                writer.accept(job);
                if (clearDispatchInFlight && job.getId() != null) {
                    analysisJobClaimService.setDispatchInFlight(job.getId(), false);
                }
            }
            return;
        }
        boolean applied = analysisJobClaimService.applyIfLeaseHeld(lease, fresh -> {
            writer.accept(fresh);
            copyJobState(fresh, job);
        }, clearDispatchInFlight);
        if (!applied) {
            log.warn("job write skipped because scheduler lease is no longer held");
        }
    }

    private void copyJobState(AnalysisJob source, AnalysisJob target) {
        if (source == null || target == null || source == target) {
            return;
        }
        target.setStatus(source.getStatus());
        target.setAcceptedAt(source.getAcceptedAt());
        target.setStartedAt(source.getStartedAt());
        target.setFinishedAt(source.getFinishedAt());
        target.setRetryCount(source.getRetryCount());
        target.setErrorCode(source.getErrorCode());
        target.setErrorMessage(source.getErrorMessage());
        target.setUpdatedAt(source.getUpdatedAt());
    }

    private boolean isPastPending(AnalysisJob job) {
        return AnalysisJob.STATUS_PROCESSING.equals(job.getStatus())
                || AnalysisJob.STATUS_COMPLETED.equals(job.getStatus())
                || AnalysisJob.STATUS_FAILED.equals(job.getStatus());
    }

    private boolean isNonCounting(String errorCode) {
        return errorCode != null && NON_COUNTING_DISPATCH_ERROR_CODES.contains(errorCode);
    }

    private boolean shouldFetchTerminalBody(AnalysisJob job, FastApiAcceptanceResult result) {
        if (result == null || !result.isRemoteExists() || job == null) {
            return false;
        }
        String remoteStatus = result.getRemoteStatus();
        return ("COMPLETED".equals(remoteStatus) || "FAILED".equals(remoteStatus))
                && AnalysisJob.STATUS_PENDING.equals(job.getStatus());
    }

    private void fetchTerminalBody(AnalysisJob job, FastApiAcceptanceResult result, SchedulerLease lease) {
        if (!shouldFetchTerminalBody(job, result)) {
            return;
        }
        try {
            FastApiJobStatusResponse response = fastApiAnalysisClient.getJobStatus(job.getId());
            if (response == null || !FastApiJobStatusResponse.OUTCOME_REMOTE.equals(response.getOutcome())) {
                return;
            }
            if (!"COMPLETED".equals(response.getStatus()) && !"FAILED".equals(response.getStatus())) {
                return;
            }
            applyFetchedStatus(job, response, lease);
        } catch (RuntimeException e) {
            log.warn("FastAPI status follow-up failed; recovery will retry");
        }
    }

    private FastApiAcceptanceResult requestFailedResult() {
        FastApiAcceptanceResult result = new FastApiAcceptanceResult();
        result.setErrorCode(FastApiAcceptanceResult.ERROR_REQUEST_FAILED);
        result.setErrorMessage("FastAPI request failed");
        return result;
    }

    private FastApiAcceptanceResult failureResult(Throwable error) {
        if (FastApiAnalysisClient.isTransportTimeout(error)) {
            FastApiAcceptanceResult result = new FastApiAcceptanceResult();
            result.setOutcome(FastApiAcceptanceResult.OUTCOME_TIMEOUT);
            result.setErrorCode(FastApiAcceptanceResult.ERROR_TIMEOUT);
            result.setErrorMessage("FastAPI request timed out");
            return result;
        }
        if (FastApiAnalysisClient.isNetworkIoFailure(error)) {
            FastApiAcceptanceResult result = new FastApiAcceptanceResult();
            result.setOutcome(FastApiAcceptanceResult.OUTCOME_CONNECTION_FAILED);
            result.setErrorCode(FastApiAcceptanceResult.ERROR_CONNECTION);
            result.setErrorMessage("FastAPI connection failed");
            return result;
        }
        return requestFailedResult();
    }

    private void applyDispatchFailure(AnalysisJob job, FastApiAcceptanceResult failed) {
        if (isNonCounting(failed.getErrorCode())) {
            keepPending(job, failed.getErrorCode(), failed.getErrorMessage());
            return;
        }
        scheduleOrExhaust(job, failed.getErrorCode(), failed.getErrorMessage());
    }

    private void keepPending(AnalysisJob job, String errorCode, String errorMessage) {
        if (isPastPending(job)) {
            return;
        }
        job.setStatus(AnalysisJob.STATUS_PENDING);
        job.setErrorCode(errorCode);
        job.setErrorMessage(errorMessage);
        job.setUpdatedAt(LocalDateTime.now());
        analysisJobRepository.save(job);
    }

    private void applyAcceptedBody(AnalysisJob job, FastApiAcceptanceResult result) {
        rememberAcceptedPending(job, result);
    }

    private void applyRemoteBody(AnalysisJob job, FastApiAcceptanceResult result) {
        String remoteStatus = result.getRemoteStatus();
        if (!"PROCESSING".equals(remoteStatus)
                && !"COMPLETED".equals(remoteStatus)
                && !"FAILED".equals(remoteStatus)) {
            return;
        }
        rememberAcceptedPending(job, result);
        log.info("FastAPI job already exists with status {}", remoteStatus);
    }

    private void rememberAcceptedPending(AnalysisJob job, FastApiAcceptanceResult result) {
        if (!AnalysisJob.STATUS_PENDING.equals(job.getStatus())) {
            return;
        }
        job.setStatus(AnalysisJob.STATUS_PENDING);
        if (result.getAcceptedAt() != null) {
            job.setAcceptedAt(result.getAcceptedAt());
        }
        job.setErrorCode(null);
        job.setErrorMessage(null);
        job.setUpdatedAt(LocalDateTime.now());
        analysisJobRepository.save(job);
        log.info("FastAPI job accepted");
        log.info("accepted_at updated");
    }

    private void applyResult(AnalysisJob job, FastApiAcceptanceResult result) {
        MDC.put("status", job.getStatus());
        if (responseJobMismatches(job, result)) {
            log.error("FastAPI response job_id did not match");
            rememberNonRetry(job, FastApiAcceptanceResult.ERROR_RESPONSE_INVALID, "FastAPI response job_id did not match");
            return;
        }
        if (result.isAccepted()) {
            applyAcceptedBody(job, result);
            return;
        }
        if (result.isRemoteExists()) {
            applyRemoteBody(job, result);
            return;
        }
        if (FastApiAcceptanceResult.OUTCOME_CLIENT_ERROR.equals(result.getOutcome())) {
            MDC.put("error_type", result.getErrorCode());
            if (isPastPending(job)) {
                return;
            }
            job.setStatus(AnalysisJob.STATUS_FAILED);
            job.setErrorCode(result.getErrorCode());
            job.setErrorMessage(result.getErrorMessage());
            job.setUpdatedAt(LocalDateTime.now());
            analysisJobRepository.save(job);
            log.error("FastAPI request failed");
            return;
        }
        if (result.isRetryable()) {
            MDC.put("error_type", result.getErrorCode());
            if (FastApiAcceptanceResult.OUTCOME_TIMEOUT.equals(result.getOutcome())) {
                log.error("FastAPI request timed out");
            } else {
                log.error("FastAPI request failed");
            }
            if (isPastPending(job)) {
                return;
            }
            if (isNonCounting(result.getErrorCode())) {
                keepPending(job, result.getErrorCode(), result.getErrorMessage());
            } else {
                scheduleOrExhaust(job, result.getErrorCode(), result.getErrorMessage());
            }
            return;
        }

        MDC.put("error_type", result.getErrorCode());
        log.error("FastAPI request failed");
        rememberNonRetry(job, result.getErrorCode(), result.getErrorMessage());
    }

    private void scheduleOrExhaust(AnalysisJob job, String errorCode, String errorMessage) {
        if (isPastPending(job)) {
            return;
        }
        if (resendCount(job) >= AnalysisJob.MAX_DISPATCH_RESENDS) {
            markRetryExhausted(job, errorCode, errorMessage);
            return;
        }
        job.setStatus(AnalysisJob.STATUS_PENDING);
        job.setErrorCode(errorCode);
        job.setErrorMessage(errorMessage);
        job.setUpdatedAt(LocalDateTime.now());
        analysisJobRepository.save(job);
    }

    private void markRetryExhausted(AnalysisJob job, String lastErrorCode, String lastErrorMessage) {
        if (isPastPending(job)) {
            return;
        }
        job.setStatus(AnalysisJob.STATUS_FAILED);
        job.setErrorCode(AnalysisJob.ERROR_DISPATCH_RETRY_EXHAUSTED);
        if (lastErrorMessage == null || lastErrorMessage.isBlank()) {
            job.setErrorMessage("FastAPI dispatch retry cap exceeded");
        } else {
            job.setErrorMessage(lastErrorMessage);
        }
        job.setUpdatedAt(LocalDateTime.now());
        analysisJobRepository.save(job);
        MDC.put("error_type", AnalysisJob.ERROR_DISPATCH_RETRY_EXHAUSTED);
        log.error("FastAPI dispatch retry cap exceeded. lastErrorCode={}", lastErrorCode);
    }

    private void rememberNonRetry(AnalysisJob job, String errorCode, String errorMessage) {
        if (isPastPending(job)) {
            return;
        }
        job.setStatus(AnalysisJob.STATUS_PENDING);
        job.setErrorCode(errorCode);
        job.setErrorMessage(errorMessage);
        job.setUpdatedAt(LocalDateTime.now());
        analysisJobRepository.save(job);
    }

    private void applyStatusResponse(AnalysisJob job, FastApiJobStatusResponse response, SchedulerLease lease) {
        if (response == null) {
            return;
        }
        writeJob(job, lease, current -> applyStatusResponseLocked(current, response), false);
    }

    private void applyStatusResponseLocked(AnalysisJob job, FastApiJobStatusResponse response) {
        if (FastApiJobStatusResponse.OUTCOME_NOT_FOUND.equals(response.getOutcome())) {
            rememberGetNotFound(job);
            return;
        }
        if (!FastApiJobStatusResponse.OUTCOME_REMOTE.equals(response.getOutcome())) {
            return;
        }
        if ("ACCEPTED".equals(response.getStatus())) {
            applyAcceptedStatus(job, response);
            return;
        }
        if ("COMPLETED".equals(response.getStatus())) {
            analysisResultPersistService.persistFromGet(job.getId(), response);
            return;
        }
        if ("FAILED".equals(response.getStatus())) {
            applyFailedStatus(job, response);
        }
    }

    private void applyAcceptedStatus(AnalysisJob job, FastApiJobStatusResponse response) {
        if (isTerminalStatus(job) || response.getAcceptedAt() == null) {
            return;
        }
        job.setAcceptedAt(response.getAcceptedAt());
        job.setErrorCode(null);
        job.setErrorMessage(null);
        job.setUpdatedAt(LocalDateTime.now());
        analysisJobRepository.save(job);
    }

    private void applyFailedStatus(AnalysisJob job, FastApiJobStatusResponse response) {
        if (AnalysisJob.STATUS_COMPLETED.equals(job.getStatus())
                || AnalysisJob.STATUS_FAILED.equals(job.getStatus())) {
            return;
        }
        job.setStatus(AnalysisJob.STATUS_FAILED);
        if (response.getErrorCode() != null) {
            job.setErrorCode(response.getErrorCode());
        }
        if (response.getErrorMessage() != null) {
            job.setErrorMessage(response.getErrorMessage());
        }
        if (response.getFinishedAt() != null) {
            job.setFinishedAt(response.getFinishedAt());
        }
        job.setUpdatedAt(LocalDateTime.now());
        analysisJobRepository.save(job);
    }

    private void rememberGetNotFound(AnalysisJob job) {
        if (isTerminalStatus(job)) {
            return;
        }
        if (AnalysisJob.ERROR_GET_NOT_FOUND_EXHAUSTED.equals(job.getErrorCode())) {
            return;
        }
        if (AnalysisJob.ERROR_GET_NOT_FOUND.equals(job.getErrorCode())) {
            job.setErrorCode(AnalysisJob.ERROR_GET_NOT_FOUND_EXHAUSTED);
            job.setErrorMessage("FastAPI job was not found on repeated GET");
            job.setUpdatedAt(LocalDateTime.now());
            analysisJobRepository.save(job);
            log.warn("GET not found exhausted; automatic recovery stopped");
            return;
        }
        job.setErrorCode(AnalysisJob.ERROR_GET_NOT_FOUND);
        job.setErrorMessage("GET recovery is still needed");
        job.setUpdatedAt(LocalDateTime.now());
        analysisJobRepository.save(job);
    }

    private boolean isTerminalStatus(AnalysisJob job) {
        return AnalysisJob.STATUS_FAILED.equals(job.getStatus())
                || AnalysisJob.STATUS_COMPLETED.equals(job.getStatus());
    }

    private boolean isAwaitingRetry(AnalysisJob job) {
        return AnalysisJob.STATUS_PENDING.equals(job.getStatus())
                && job.getErrorCode() != null
                && RETRYABLE_ERROR_CODES.contains(job.getErrorCode());
    }

    private boolean isRetryDue(AnalysisJob job, int resendsAlreadySent) {
        LocalDateTime updatedAt = job.getUpdatedAt();
        if (updatedAt == null) {
            return true;
        }
        long delaySeconds = resendsAlreadySent <= 0
                ? FIRST_RETRY_DELAY_SECONDS
                : SECOND_RETRY_DELAY_SECONDS;
        return !updatedAt.plusSeconds(delaySeconds).isAfter(LocalDateTime.now());
    }

    private boolean responseJobMismatches(AnalysisJob job, FastApiAcceptanceResult result) {
        String responseJobId = result.getResponseJobId();
        if (responseJobId == null || job.getId() == null) {
            return false;
        }
        return !responseJobId.equals(job.getId().toString());
    }

    private int resendCount(AnalysisJob job) {
        return job.getRetryCount() == null ? 0 : job.getRetryCount();
    }

    private void putJobContext(AnalysisJob job) {
        if (job.getId() != null) {
            MDC.put("job_id", job.getId().toString());
        }
        if (job.getVideoId() != null) {
            MDC.put("video_id", job.getVideoId().toString());
        }
    }

    private void clearJobContext() {
        MDC.remove("job_id");
        MDC.remove("video_id");
        MDC.remove("duration_ms");
        MDC.remove("status");
        MDC.remove("error_type");
    }
}
