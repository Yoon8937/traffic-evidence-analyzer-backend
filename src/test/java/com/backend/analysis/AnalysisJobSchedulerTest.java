package com.backend.analysis;

import com.backend.config.AnalysisSchedulerConfig;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.backend.video.Video;
import com.backend.video.VideoRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.TimeZone;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AnalysisJobSchedulerTest {

    @Mock
    private AnalysisJobClaimService claimService;
    @Mock
    private AnalysisJobService analysisJobService;
    @Mock
    private VideoRepository videoRepository;
    @Mock
    private FastApiAnalysisClient fastApiAnalysisClient;

    private AnalysisSchedulerProperties properties;
    private AnalysisJobScheduler scheduler;

    @BeforeEach
    void setUp() {
        properties = new AnalysisSchedulerProperties();
        scheduler = new AnalysisJobScheduler(
                properties,
                claimService,
                analysisJobService,
                videoRepository,
                fastApiAnalysisClient
        );
    }

    @Test
    void dispatchRetriesRetryableJobsAndIsolatesFailures() {
        AnalysisJob first = pendingRetryJob();
        AnalysisJob second = pendingRetryJob();
        ClaimedJob firstClaimed = claimed(first, AnalysisJob.SCHEDULER_TASK_DISPATCH);
        ClaimedJob secondClaimed = claimed(second, AnalysisJob.SCHEDULER_TASK_DISPATCH);
        Video video = new Video();
        video.setS3Key("videos/a.MOV");
        when(claimService.claimDispatchJobs(anyInt(), any(), anyInt(), eq(scheduler.instanceId())))
                .thenReturn(List.of(firstClaimed, secondClaimed));
        when(videoRepository.findById(first.getVideoId())).thenReturn(Optional.of(video));
        when(videoRepository.findById(second.getVideoId())).thenReturn(Optional.of(video));
        doThrow(new RuntimeException("first failed"))
                .when(analysisJobService).dispatchToFastApi(eq(first), any(), eq(firstClaimed.getLease()));

        scheduler.dispatchRetries();

        verify(analysisJobService).dispatchToFastApi(second, "videos/a.MOV", secondClaimed.getLease());
        verify(claimService).releaseLease(firstClaimed.getLease());
        verify(claimService).releaseLease(secondClaimed.getLease());
    }

    @Test
    void dispatchSkipsJobsWithoutObjectKey() {
        AnalysisJob job = pendingRetryJob();
        ClaimedJob claimed = claimed(job, AnalysisJob.SCHEDULER_TASK_DISPATCH);
        when(claimService.claimDispatchJobs(anyInt(), any(), anyInt(), eq(scheduler.instanceId())))
                .thenReturn(List.of(claimed));
        when(videoRepository.findById(job.getVideoId())).thenReturn(Optional.empty());

        scheduler.dispatchRetries();

        verify(analysisJobService, never()).dispatchToFastApi(any(), any(), any());
        verify(claimService).releaseLease(claimed.getLease());
    }

    @Test
    void recoverStatusesProcessClaimedJobs() {
        AnalysisJob job = AnalysisJob.pendingJob(UUID.randomUUID());
        job.setAcceptedAt(LocalDateTime.now());
        ClaimedJob claimed = claimed(job, AnalysisJob.SCHEDULER_TASK_RECOVERY);
        FastApiJobStatusResponse response = new FastApiJobStatusResponse();
        response.setOutcome(FastApiJobStatusResponse.OUTCOME_REMOTE);
        response.setStatus("ACCEPTED");
        when(claimService.claimRecoveryJobs(anyInt(), any(), anyInt(), eq(scheduler.instanceId())))
                .thenReturn(List.of(claimed));
        when(analysisJobService.recoverJobStatus(job, claimed.getLease())).thenReturn(response);

        scheduler.recoverStatuses();

        verify(analysisJobService).recoverJobStatus(job, claimed.getLease());
        verify(claimService).releaseLease(claimed.getLease());
    }

    @Test
    void timeoutCompletedUsesSharedPersistPath() {
        AnalysisJob job = processingJob();
        ClaimedJob claimed = claimed(job, AnalysisJob.SCHEDULER_TASK_TIMEOUT);
        FastApiJobStatusResponse response = remote("COMPLETED");
        when(claimService.claimTimeoutJobs(anyInt(), any(), any(), anyInt(), eq(scheduler.instanceId())))
                .thenReturn(List.of(claimed));
        when(fastApiAnalysisClient.getJobStatus(job.getId())).thenReturn(response);

        scheduler.checkProcessingTimeouts();

        verify(analysisJobService).applyFetchedStatus(job, response, claimed.getLease());
        verify(analysisJobService, never()).markProcessingTimeout(any(), any());
        verify(claimService).releaseLease(claimed.getLease());
    }

    @Test
    void timeoutFailedUsesExistingFailedPath() {
        AnalysisJob job = processingJob();
        ClaimedJob claimed = claimed(job, AnalysisJob.SCHEDULER_TASK_TIMEOUT);
        FastApiJobStatusResponse response = remote("FAILED");
        when(claimService.claimTimeoutJobs(anyInt(), any(), any(), anyInt(), eq(scheduler.instanceId())))
                .thenReturn(List.of(claimed));
        when(fastApiAnalysisClient.getJobStatus(job.getId())).thenReturn(response);

        scheduler.checkProcessingTimeouts();

        verify(analysisJobService).applyFetchedStatus(job, response, claimed.getLease());
        verify(analysisJobService, never()).markProcessingTimeout(any(), any());
    }

    @Test
    void timeoutStillProcessingMarksFailed() {
        AnalysisJob job = processingJob();
        ClaimedJob claimed = claimed(job, AnalysisJob.SCHEDULER_TASK_TIMEOUT);
        FastApiJobStatusResponse response = remote("PROCESSING");
        when(claimService.claimTimeoutJobs(anyInt(), any(), any(), anyInt(), eq(scheduler.instanceId())))
                .thenReturn(List.of(claimed));
        when(fastApiAnalysisClient.getJobStatus(job.getId())).thenReturn(response);

        scheduler.checkProcessingTimeouts();

        verify(analysisJobService).markProcessingTimeout(job, claimed.getLease());
        verify(analysisJobService, never()).markFastApiJobNotFound(any(), any());
    }

    @Test
    void timeoutNotFoundMarksFailed() {
        AnalysisJob job = processingJob();
        ClaimedJob claimed = claimed(job, AnalysisJob.SCHEDULER_TASK_TIMEOUT);
        FastApiJobStatusResponse response = new FastApiJobStatusResponse();
        response.setOutcome(FastApiJobStatusResponse.OUTCOME_NOT_FOUND);
        when(claimService.claimTimeoutJobs(anyInt(), any(), any(), anyInt(), eq(scheduler.instanceId())))
                .thenReturn(List.of(claimed));
        when(fastApiAnalysisClient.getJobStatus(job.getId())).thenReturn(response);

        scheduler.checkProcessingTimeouts();

        verify(analysisJobService).markFastApiJobNotFound(job, claimed.getLease());
        verify(analysisJobService, never()).markProcessingTimeout(any(), any());
        verify(analysisJobService, never()).applyFetchedStatus(any(), any(), any());
        verify(claimService).releaseLease(claimed.getLease());
    }

    @Test
    void timeoutServerErrorDoesNotFailJob() {
        AnalysisJob job = processingJob();
        ClaimedJob claimed = claimed(job, AnalysisJob.SCHEDULER_TASK_TIMEOUT);
        FastApiJobStatusResponse response = new FastApiJobStatusResponse();
        response.setOutcome(FastApiJobStatusResponse.OUTCOME_SERVER_ERROR);
        when(claimService.claimTimeoutJobs(anyInt(), any(), any(), anyInt(), eq(scheduler.instanceId())))
                .thenReturn(List.of(claimed));
        when(fastApiAnalysisClient.getJobStatus(job.getId())).thenReturn(response);

        scheduler.checkProcessingTimeouts();

        verify(analysisJobService, never()).markFastApiJobNotFound(any(), any());
        verify(analysisJobService, never()).markProcessingTimeout(any(), any());
        verify(analysisJobService, never()).applyFetchedStatus(any(), any(), any());
        verify(claimService).releaseLease(claimed.getLease());
    }

    @Test
    void timeoutTransportErrorDoesNotFailJob() {
        AnalysisJob job = processingJob();
        ClaimedJob claimed = claimed(job, AnalysisJob.SCHEDULER_TASK_TIMEOUT);
        FastApiJobStatusResponse response = new FastApiJobStatusResponse();
        response.setOutcome(FastApiJobStatusResponse.OUTCOME_TIMEOUT);
        when(claimService.claimTimeoutJobs(anyInt(), any(), any(), anyInt(), eq(scheduler.instanceId())))
                .thenReturn(List.of(claimed));
        when(fastApiAnalysisClient.getJobStatus(job.getId())).thenReturn(response);

        scheduler.checkProcessingTimeouts();

        verify(analysisJobService, never()).markProcessingTimeout(any(), any());
        verify(analysisJobService, never()).markFastApiJobNotFound(any(), any());
        verify(analysisJobService, never()).applyFetchedStatus(any(), any(), any());
        verify(claimService).releaseLease(claimed.getLease());
    }

    @Test
    void dispatchStopsCycleWhenQueueIsFullAndReleasesRemainingLease() {
        assertCycleStops(FastApiAcceptanceResult.ERROR_QUEUE_FULL);
        assertCycleStops(FastApiAcceptanceResult.ERROR_WORKER_UNAVAILABLE);
        assertCycleStops(FastApiAcceptanceResult.ERROR_CONNECTION);
        assertCycleStops(FastApiAcceptanceResult.ERROR_TIMEOUT);
    }

    @Test
    void dispatchContinuesAfterServerError() {
        AnalysisJob first = pendingRetryJob();
        AnalysisJob second = pendingRetryJob();
        ClaimedJob firstClaimed = claimed(first, AnalysisJob.SCHEDULER_TASK_DISPATCH);
        ClaimedJob secondClaimed = claimed(second, AnalysisJob.SCHEDULER_TASK_DISPATCH);
        Video video = video();
        when(claimService.claimDispatchJobs(anyInt(), any(), anyInt(), eq(scheduler.instanceId())))
                .thenReturn(List.of(firstClaimed, secondClaimed));
        when(videoRepository.findById(any())).thenReturn(Optional.of(video));
        when(analysisJobService.dispatchToFastApi(eq(first), any(), eq(firstClaimed.getLease())))
                .thenReturn(failure(FastApiAcceptanceResult.ERROR_SERVER));

        scheduler.dispatchRetries();

        verify(analysisJobService).dispatchToFastApi(second, "videos/a.MOV", secondClaimed.getLease());
        verify(claimService).releaseLease(firstClaimed.getLease());
        verify(claimService).releaseLease(secondClaimed.getLease());
    }

    @Test
    void oldUnacceptedJobWarnsWithoutFailing() {
        AnalysisJob job = AnalysisJob.pendingJob(UUID.randomUUID());
        job.setCreatedAt(LocalDateTime.now().minusSeconds(3600));
        ClaimedJob claimed = claimed(job, AnalysisJob.SCHEDULER_TASK_DISPATCH);
        when(claimService.claimDispatchJobs(anyInt(), any(), anyInt(), eq(scheduler.instanceId())))
                .thenReturn(List.of(claimed));
        when(videoRepository.findById(job.getVideoId())).thenReturn(Optional.of(video()));
        Logger logger = (Logger) LoggerFactory.getLogger(AnalysisJobScheduler.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        Level previous = logger.getLevel();
        logger.setLevel(Level.WARN);
        try {
            scheduler.dispatchRetries();
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(previous);
        }

        assertEquals(AnalysisJob.STATUS_PENDING, job.getStatus());
        assertNull(job.getErrorCode());
        assertTrue(appender.list.stream().anyMatch(event ->
                event.getLevel() == Level.WARN
                        && event.getFormattedMessage().contains("unaccepted analysis job exceeded warn threshold")));
        verify(analysisJobService).dispatchToFastApi(job, "videos/a.MOV", claimed.getLease());
    }

    @Test
    void recentUnacceptedJobDoesNotWarn() {
        AnalysisJob job = AnalysisJob.pendingJob(UUID.randomUUID());
        job.setCreatedAt(LocalDateTime.now().minusSeconds(3599));
        ClaimedJob claimed = claimed(job, AnalysisJob.SCHEDULER_TASK_DISPATCH);
        when(claimService.claimDispatchJobs(anyInt(), any(), anyInt(), eq(scheduler.instanceId())))
                .thenReturn(List.of(claimed));
        when(videoRepository.findById(job.getVideoId())).thenReturn(Optional.of(video()));
        Logger logger = (Logger) LoggerFactory.getLogger(AnalysisJobScheduler.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            scheduler.dispatchRetries();
        } finally {
            logger.detachAppender(appender);
        }

        assertFalse(appender.list.stream().anyMatch(event ->
                event.getFormattedMessage().contains("unaccepted analysis job exceeded warn threshold")));
        assertEquals(AnalysisJob.STATUS_PENDING, job.getStatus());
    }

    @Test
    void schedulerDefaultsStayOffWithThirtySecondDispatchAndOneHourWarn() {
        assertFalse(properties.getScheduler().isEnabled());
        assertEquals(30000L, properties.getScheduler().getDispatchIntervalMs());
        assertEquals(10000L, properties.getScheduler().getRecoveryIntervalMs());
        assertEquals(30000L, properties.getScheduler().getTimeoutIntervalMs());
        assertEquals(3600L, properties.getUnacceptedWarnSeconds());
    }

    private ClaimedJob claimed(AnalysisJob job, String task) {
        return new ClaimedJob(
                job,
                new SchedulerLease(job.getId(), scheduler.instanceId(), task, UUID.randomUUID().toString())
        );
    }

    private void assertCycleStops(String errorCode) {
        AnalysisJob first = pendingRetryJob();
        AnalysisJob second = pendingRetryJob();
        ClaimedJob firstClaimed = claimed(first, AnalysisJob.SCHEDULER_TASK_DISPATCH);
        ClaimedJob secondClaimed = claimed(second, AnalysisJob.SCHEDULER_TASK_DISPATCH);
        when(claimService.claimDispatchJobs(anyInt(), any(), anyInt(), eq(scheduler.instanceId())))
                .thenReturn(List.of(firstClaimed, secondClaimed));
        when(videoRepository.findById(first.getVideoId())).thenReturn(Optional.of(video()));
        when(analysisJobService.dispatchToFastApi(eq(first), any(), eq(firstClaimed.getLease())))
                .thenReturn(failure(errorCode));

        scheduler.dispatchRetries();

        verify(analysisJobService, never()).dispatchToFastApi(eq(second), any(), any());
        verify(claimService).releaseLease(firstClaimed.getLease());
        verify(claimService).releaseLease(secondClaimed.getLease());
    }

    @Test
    void timeoutClaimComparesStartedAtInUtcWallClock() {
        TimeZone previous = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("Asia/Seoul"));
        try {
            ArgumentCaptor<LocalDateTime> leaseNow = ArgumentCaptor.forClass(LocalDateTime.class);
            ArgumentCaptor<LocalDateTime> startedBefore = ArgumentCaptor.forClass(LocalDateTime.class);
            when(claimService.claimTimeoutJobs(
                    anyInt(),
                    leaseNow.capture(),
                    startedBefore.capture(),
                    anyInt(),
                    eq(scheduler.instanceId())
            )).thenReturn(List.of());

            scheduler.checkProcessingTimeouts();

            LocalDateTime utcCutoff = LocalDateTime.now(ZoneOffset.UTC).minusMinutes(30);
            LocalDateTime seoulNow = LocalDateTime.now(ZoneId.of("Asia/Seoul"));
            assertTrue(Math.abs(Duration.between(utcCutoff, startedBefore.getValue()).getSeconds()) <= 2);
            assertTrue(Math.abs(Duration.between(seoulNow, leaseNow.getValue()).getSeconds()) <= 2);
            long expectedGap = Duration.between(utcCutoff, seoulNow).getSeconds();
            long actualGap = Duration.between(startedBefore.getValue(), leaseNow.getValue()).getSeconds();
            assertTrue(Math.abs(actualGap - expectedGap) <= 3);
        } finally {
            TimeZone.setDefault(previous);
        }
    }

    @Test
    void startupLogsSchedulerEnabledAndDispatchInterval() {
        Logger logger = (Logger) LoggerFactory.getLogger(AnalysisSchedulerConfig.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            new AnalysisSchedulerConfig(new AnalysisSchedulerProperties());
        } finally {
            logger.detachAppender(appender);
        }
        assertTrue(appender.list.stream().anyMatch(event ->
                event.getLevel() == Level.INFO
                        && event.getFormattedMessage().contains("enabled=false")
                        && event.getFormattedMessage().contains("dispatchIntervalMs=30000")));
    }

    private FastApiAcceptanceResult failure(String errorCode) {
        FastApiAcceptanceResult result = new FastApiAcceptanceResult();
        result.setErrorCode(errorCode);
        return result;
    }

    private Video video() {
        Video video = new Video();
        video.setS3Key("videos/a.MOV");
        return video;
    }

    private AnalysisJob pendingRetryJob() {
        AnalysisJob job = AnalysisJob.pendingJob(UUID.randomUUID());
        job.setErrorCode(FastApiAcceptanceResult.ERROR_QUEUE_FULL);
        return job;
    }

    private AnalysisJob processingJob() {
        AnalysisJob job = AnalysisJob.pendingJob(UUID.randomUUID());
        job.setStatus(AnalysisJob.STATUS_PROCESSING);
        job.setStartedAt(LocalDateTime.now().minusHours(1));
        return job;
    }

    private FastApiJobStatusResponse remote(String status) {
        FastApiJobStatusResponse response = new FastApiJobStatusResponse();
        response.setOutcome(FastApiJobStatusResponse.OUTCOME_REMOTE);
        response.setStatus(status);
        return response;
    }
}
