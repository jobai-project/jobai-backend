package com.jobai.backend.domain.privatejobposting.scheduler;

import com.jobai.backend.domain.privatejobposting.service.PrivateJobBatchCollectService;
import com.jobai.backend.domain.privatejobposting.service.PrivateJobPostingService;
import com.jobai.backend.domain.matching.service.BatchNotificationHelper;
import com.jobai.backend.domain.matching.service.PrivateMatchBatchService;
import com.jobai.backend.domain.matching.service.PublicMatchBatchService;
import com.jobai.backend.domain.matching.service.ScoringDispatcher;
import com.jobai.backend.domain.member.entity.Member;
import com.jobai.backend.domain.publicInstitution.service.JobDataSyncService;
import com.jobai.backend.domain.search.service.EmbeddingBatchService;
import com.jobai.backend.global.kafka.producer.KafkaPipelineProducer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.kafka.KafkaException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class
DailyJobSchedulerTest {

    private PrivateJobBatchCollectService privateJobBatchCollectService;
    private PrivateJobPostingService privateJobPostingService;
    private JobDataSyncService jobDataSyncService;
    private EmbeddingBatchService embeddingBatchService;
    private PrivateMatchBatchService privateMatchBatchService;
    private PublicMatchBatchService publicMatchBatchService;
    private BatchNotificationHelper batchNotificationHelper;

    private DailyJobScheduler scheduler;

    @BeforeEach
    void setUp() {
        privateJobBatchCollectService = Mockito.mock(PrivateJobBatchCollectService.class);
        privateJobPostingService = Mockito.mock(PrivateJobPostingService.class);
        jobDataSyncService = Mockito.mock(JobDataSyncService.class);
        embeddingBatchService = Mockito.mock(EmbeddingBatchService.class);
        privateMatchBatchService = Mockito.mock(PrivateMatchBatchService.class);
        publicMatchBatchService = Mockito.mock(PublicMatchBatchService.class);
        batchNotificationHelper = Mockito.mock(BatchNotificationHelper.class);

        Mockito.when(privateMatchBatchService.scoreNewAndUpdatedPostings())
                .thenReturn(new BatchNotificationHelper.BatchScoringResult("", java.util.Map.of()));
        Mockito.when(publicMatchBatchService.scoreNewAndUpdatedPostings())
                .thenReturn(new BatchNotificationHelper.BatchScoringResult("", java.util.Map.of()));

        @SuppressWarnings("unchecked")
        ObjectProvider<ScoringDispatcher> scoringDispatcherProvider = Mockito.mock(ObjectProvider.class);
        @SuppressWarnings("unchecked")
        ObjectProvider<KafkaPipelineProducer> pipelineProducerProvider = Mockito.mock(ObjectProvider.class);

        scheduler = new DailyJobScheduler(
                privateJobBatchCollectService,
                privateJobPostingService,
                jobDataSyncService,
                embeddingBatchService,
                privateMatchBatchService,
                publicMatchBatchService,
                batchNotificationHelper,
                scoringDispatcherProvider,
                pipelineProducerProvider,
                Mockito.mock(ApplicationEventPublisher.class),
                false,
                false
        );
    }

    @Test
    @DisplayName("정상 실행 시 7개 단계가 순서대로 호출된다")
    void runDailyPipeline_정상실행_순서검증() {
        scheduler.runDailyPipeline();

        InOrder inOrder = inOrder(
                privateJobBatchCollectService, privateJobPostingService, jobDataSyncService,
                embeddingBatchService, privateMatchBatchService, publicMatchBatchService);
        inOrder.verify(privateJobBatchCollectService).collectAll();
        inOrder.verify(jobDataSyncService).syncPublicJobOpenings();
        inOrder.verify(privateJobPostingService).classifyUnclassified(100);
        inOrder.verify(privateJobPostingService).classifyMissingEmploymentTypes(100);
        inOrder.verify(privateJobPostingService).classifyMissingRegions(100);
        inOrder.verify(embeddingBatchService).generateMissingResumeEmbeddings();
        inOrder.verify(embeddingBatchService).generateAllMissingEmbeddings();
        inOrder.verify(privateMatchBatchService).scoreNewAndUpdatedPostings();
        inOrder.verify(publicMatchBatchService).scoreNewAndUpdatedPostings();
    }

    @Test
    @DisplayName("예약 실행은 켜져 있을 때만 파이프라인을 돌리고, 직접 실행은 꺼져 있어도 돈다")
    void scheduledRun_스위치() {
        ReflectionTestUtils.setField(scheduler, "scheduleEnabled", false);
        scheduler.scheduledRun();
        verify(privateJobBatchCollectService, never()).collectAll();

        scheduler.runDailyPipeline();
        verify(privateJobBatchCollectService, times(1)).collectAll();

        ReflectionTestUtils.setField(scheduler, "scheduleEnabled", true);
        scheduler.scheduledRun();
        verify(privateJobBatchCollectService, times(2)).collectAll();
    }

    @Test
    @DisplayName("Step 1(사기업 수집) 실패 시에도 나머지 단계가 실행된다")
    void runDailyPipeline_step1실패_나머지실행() {
        doThrow(new RuntimeException("수집 실패"))
                .when(privateJobBatchCollectService).collectAll();

        scheduler.runDailyPipeline();

        verify(jobDataSyncService).syncPublicJobOpenings();
        verify(embeddingBatchService).generateMissingResumeEmbeddings();
        verify(embeddingBatchService).generateAllMissingEmbeddings();
        verify(privateMatchBatchService).scoreNewAndUpdatedPostings();
        verify(publicMatchBatchService).scoreNewAndUpdatedPostings();
    }

    @Test
    @DisplayName("Step 2(공기업 수집) 실패 시에도 나머지 단계가 실행된다")
    void runDailyPipeline_step2실패_나머지실행() {
        doThrow(new RuntimeException("공기업 수집 실패"))
                .when(jobDataSyncService).syncPublicJobOpenings();

        scheduler.runDailyPipeline();

        verify(privateJobBatchCollectService).collectAll();
        verify(embeddingBatchService).generateMissingResumeEmbeddings();
        verify(embeddingBatchService).generateAllMissingEmbeddings();
        verify(privateMatchBatchService).scoreNewAndUpdatedPostings();
        verify(publicMatchBatchService).scoreNewAndUpdatedPostings();
    }

    @Test
    @DisplayName("Step 5(이력서 임베딩 복구) 실패 시에도 나머지 단계가 실행된다")
    void runDailyPipeline_step5실패_나머지실행() {
        doThrow(new RuntimeException("이력서 임베딩 실패"))
                .when(embeddingBatchService).generateMissingResumeEmbeddings();

        scheduler.runDailyPipeline();

        verify(privateJobBatchCollectService).collectAll();
        verify(jobDataSyncService).syncPublicJobOpenings();
        verify(embeddingBatchService).generateAllMissingEmbeddings();
        verify(privateMatchBatchService).scoreNewAndUpdatedPostings();
        verify(publicMatchBatchService).scoreNewAndUpdatedPostings();
    }

    @Test
    @DisplayName("Step 6(공고 임베딩) 실패 시에도 Step 7이 실행된다")
    void runDailyPipeline_step6실패_나머지실행() {
        doThrow(new RuntimeException("공고 임베딩 실패"))
                .when(embeddingBatchService).generateAllMissingEmbeddings();

        scheduler.runDailyPipeline();

        verify(privateJobBatchCollectService).collectAll();
        verify(jobDataSyncService).syncPublicJobOpenings();
        verify(embeddingBatchService).generateMissingResumeEmbeddings();
        verify(privateMatchBatchService).scoreNewAndUpdatedPostings();
        verify(publicMatchBatchService).scoreNewAndUpdatedPostings();
    }

    @Test
    @DisplayName("Step 7 사기업 매칭 점수 산출 실패 시에도 공기업 매칭 점수 산출은 실행된다")
    void runDailyPipeline_step7사기업실패_공기업은계속() {
        doThrow(new RuntimeException("사기업 점수 산출 실패"))
                .when(privateMatchBatchService).scoreNewAndUpdatedPostings();

        scheduler.runDailyPipeline();

        verify(privateJobBatchCollectService).collectAll();
        verify(jobDataSyncService).syncPublicJobOpenings();
        verify(embeddingBatchService).generateMissingResumeEmbeddings();
        verify(embeddingBatchService).generateAllMissingEmbeddings();
        verify(publicMatchBatchService).scoreNewAndUpdatedPostings();
    }

    @Test
    @DisplayName("Step 7 공기업 매칭 점수 산출 실패 시에도 예외 전파 없이 정상 종료된다")
    void runDailyPipeline_step7공기업실패_정상종료() {
        doThrow(new RuntimeException("공기업 점수 산출 실패"))
                .when(publicMatchBatchService).scoreNewAndUpdatedPostings();

        scheduler.runDailyPipeline();

        verify(privateJobBatchCollectService).collectAll();
        verify(jobDataSyncService).syncPublicJobOpenings();
        verify(embeddingBatchService).generateMissingResumeEmbeddings();
        verify(embeddingBatchService).generateAllMissingEmbeddings();
        verify(privateMatchBatchService).scoreNewAndUpdatedPostings();
    }

    @Test
    @DisplayName("kafkaScoringEnabled=true이면 ScoringDispatcher를 호출하고 동기 스코어링은 호출하지 않는다")
    void runDailyPipeline_kafkaScoring활성_dispatcher호출() {
        ScoringDispatcher dispatcher = Mockito.mock(ScoringDispatcher.class);
        when(dispatcher.dispatchPrivateScoring())
                .thenReturn(new ScoringDispatcher.DispatchResult("test-run-id", 10));

        @SuppressWarnings("unchecked")
        ObjectProvider<ScoringDispatcher> dispatcherProvider = Mockito.mock(ObjectProvider.class);
        when(dispatcherProvider.getIfAvailable()).thenReturn(dispatcher);

        @SuppressWarnings("unchecked")
        ObjectProvider<KafkaPipelineProducer> pipelineProducerProvider = Mockito.mock(ObjectProvider.class);

        DailyJobScheduler kafkaScheduler = new DailyJobScheduler(
                privateJobBatchCollectService,
                privateJobPostingService,
                jobDataSyncService,
                embeddingBatchService,
                privateMatchBatchService,
                publicMatchBatchService,
                batchNotificationHelper,
                dispatcherProvider,
                pipelineProducerProvider,
                Mockito.mock(ApplicationEventPublisher.class),
                true,   // kafkaScoringEnabled
                false
        );

        kafkaScheduler.runDailyPipeline();

        // Kafka dispatcher로 사기업 스코어링 검증
        verify(dispatcher).dispatchPrivateScoring();
        // 사기업 동기 스코어링 미호출 검증
        verify(privateMatchBatchService, never()).scoreNewAndUpdatedPostings();
        // 공기업은 동기 fallback으로 호출됨
        verify(publicMatchBatchService).scoreNewAndUpdatedPostings();
    }

    @Test
    @DisplayName("첫 이벤트 발행이 실패하면 나머지 단계를 Kafka 없이 순차로 처리한다")
    void runDailyPipeline_첫이벤트발행실패_순차처리() {
        Member member = Mockito.mock(Member.class);
        List<BatchNotificationHelper.ScoredPosting> postings = List.of(Mockito.mock(BatchNotificationHelper.ScoredPosting.class));
        when(privateMatchBatchService.scoreNewAndUpdatedPostings()).thenReturn(
                new BatchNotificationHelper.BatchScoringResult("",
                        Map.of("a", new BatchNotificationHelper.MemberNotifications(member, postings))));
        KafkaPipelineProducer producer = Mockito.mock(KafkaPipelineProducer.class);
        when(producer.sendStageComplete(any())).thenThrow(new KafkaException("Send failed"));
        when(producer.claimRun(any(), eq(KafkaPipelineProducer.RunOwner.SEQUENTIAL))).thenReturn(true);
        ScoringDispatcher dispatcher = Mockito.mock(ScoringDispatcher.class);

        kafkaPipelineScheduler(producer, dispatcher).runDailyPipeline();

        verify(privateJobPostingService).classifyUnclassified(100);
        verify(embeddingBatchService).generateAllMissingEmbeddings();
        verify(privateMatchBatchService).scoreNewAndUpdatedPostings();
        verify(publicMatchBatchService).scoreNewAndUpdatedPostings();
        verify(batchNotificationHelper, times(1)).sendIfNeeded(member, postings, "새 추천 공고", false);
        verifyNoInteractions(dispatcher);
    }

    @Test
    @DisplayName("발행이 실패로 보였지만 이벤트가 이미 처리 중이면 순차 경로를 시작하지 않는다")
    void runDailyPipeline_이벤트가이미처리중_순차처리안함() {
        KafkaPipelineProducer producer = Mockito.mock(KafkaPipelineProducer.class);
        when(producer.sendStageComplete(any()))
                .thenReturn(CompletableFuture.failedFuture(new KafkaException("timeout")));
        when(producer.claimRun(any(), any())).thenReturn(false);

        kafkaPipelineScheduler(producer, Mockito.mock(ScoringDispatcher.class)).runDailyPipeline();

        verifyNoInteractions(privateJobPostingService, embeddingBatchService,
                privateMatchBatchService, publicMatchBatchService, batchNotificationHelper);
    }

    @Test
    @DisplayName("첫 이벤트 발행이 성공하면 나머지 단계는 Orchestrator에 맡긴다")
    void runDailyPipeline_첫이벤트발행성공_위임() {
        KafkaPipelineProducer producer = Mockito.mock(KafkaPipelineProducer.class);
        when(producer.sendStageComplete(any())).thenReturn(CompletableFuture.completedFuture(null));

        kafkaPipelineScheduler(producer, Mockito.mock(ScoringDispatcher.class)).runDailyPipeline();

        verify(producer, never()).claimRun(any(), any());
        verifyNoInteractions(privateJobPostingService, embeddingBatchService, privateMatchBatchService);
    }

    @SuppressWarnings("unchecked")
    private DailyJobScheduler kafkaPipelineScheduler(KafkaPipelineProducer producer, ScoringDispatcher dispatcher) {
        Mockito.clearInvocations(privateMatchBatchService, publicMatchBatchService);
        ObjectProvider<ScoringDispatcher> dispatcherProvider = Mockito.mock(ObjectProvider.class);
        when(dispatcherProvider.getIfAvailable()).thenReturn(dispatcher);
        ObjectProvider<KafkaPipelineProducer> producerProvider = Mockito.mock(ObjectProvider.class);
        when(producerProvider.getIfAvailable()).thenReturn(producer);
        return new DailyJobScheduler(
                privateJobBatchCollectService, privateJobPostingService, jobDataSyncService, embeddingBatchService,
                privateMatchBatchService, publicMatchBatchService, batchNotificationHelper,
                dispatcherProvider, producerProvider, Mockito.mock(ApplicationEventPublisher.class), true, true);
    }

    @Test
    @DisplayName("kafkaScoringEnabled=false이면 기존 동기 스코어링을 호출한다")
    void runDailyPipeline_kafkaScoring비활성_동기스코어링호출() {
        scheduler.runDailyPipeline();

        // 동기 스코어링 호출 검증
        verify(privateMatchBatchService).scoreNewAndUpdatedPostings();
        verify(publicMatchBatchService).scoreNewAndUpdatedPostings();
    }
}
