package com.winnerx0.calvera.analyzer.internal;

import com.winnerx0.calvera.reviews.PrReviewService;
import com.winnerx0.calvera.reviews.PrReviewView;
import com.winnerx0.calvera.reviews.ReviewWork;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.embedding.EmbeddingModel;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AnalysisValidationTests {

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {
            "null", "{}", "{\"summary\":\"\",\"findings\":[]}",
            "{\"summary\":\"complete summary\"}", "{\"findings\":[]}",
            "{\"summary\":\"complete summary\",\"findings\":[null]}",
            "{\"summary\":\"complete summary\",\"findings\":[{\"title\":\"Missing fields\"}]}",
            "{\"summary\":\"complete summary\",\"findings\":[]} trailing garbage"
    })
    void missingOrMalformedAnalysisIsRejected(String modelOutput) {
        ChatClient client = mock(ChatClient.class, RETURNS_DEEP_STUBS);
        ChatClient.Builder builder = mock(ChatClient.Builder.class);
        when(builder.build()).thenReturn(client);
        when(client.prompt().system(anyString()).user(anyString()).call().content()).thenReturn(modelOutput);

        OpenAiClient ai = new OpenAiClient(builder, mock(EmbeddingModel.class), new JsonMapper());
        assertThatThrownBy(() -> ai.detectBugs("test", "test diff")).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void completeEmptyFindingsCanBePublished() {
        ChatClient client = mock(ChatClient.class, RETURNS_DEEP_STUBS);
        ChatClient.Builder builder = mock(ChatClient.Builder.class);
        when(builder.build()).thenReturn(client);
        when(client.prompt().system(anyString()).user(anyString()).call().content())
                .thenReturn("{\"summary\":\"No bugs found.\",\"findings\":[]}");
        OpenAiClient ai = new OpenAiClient(builder, mock(EmbeddingModel.class), new JsonMapper());
        assertThat(ai.detectBugs("test", "test diff").findings()).isEmpty();
    }

    @Test
    void workerFencesAndInterruptsAJobThatExceedsItsDeadline() throws InterruptedException {
        PrReviewService reviews = mock(PrReviewService.class);
        AnalysisPipeline pipeline = mock(AnalysisPipeline.class);
        ReviewWork work = new ReviewWork(mock(PrReviewView.class), UUID.randomUUID());
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch cancelled = new CountDownLatch(1);
        when(reviews.claimNext()).thenReturn(Optional.of(work), Optional.empty());
        doAnswer(invocation -> {
            entered.countDown();
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException stopped) {
                cancelled.countDown();
                Thread.currentThread().interrupt();
            }
            return null;
        }).when(pipeline).run(work);

        WorkerPool worker = new WorkerPool(reviews, pipeline, Duration.ofMillis(500));
        worker.start();
        try {
            assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
            verify(reviews, timeout(3000)).failWork(eq(work), contains("processing time limit"));
            assertThat(cancelled.await(3, TimeUnit.SECONDS)).isTrue();
        } finally {
            worker.shutdown();
        }
    }
}
