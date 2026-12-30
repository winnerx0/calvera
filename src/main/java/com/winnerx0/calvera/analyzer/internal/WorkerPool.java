package com.winnerx0.calvera.analyzer.internal;

import com.winnerx0.calvera.reviews.PrReviewService;
import com.winnerx0.calvera.reviews.ReviewWork;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

@Slf4j
@Component
@ConditionalOnProperty(name = "calvera.review.worker.enabled", matchIfMissing = true)
class WorkerPool {

    private static final int WORKER_COUNT = 3;
    private static final int LEASE_REFRESH_SECONDS = 20;

    private final PrReviewService reviewService;
    private final AnalysisPipeline pipeline;
    private final Duration maxRuntime;

    private ExecutorService workers;
    private ExecutorService tasks;
    private ScheduledExecutorService leases;

    WorkerPool(PrReviewService reviewService, AnalysisPipeline pipeline,
               @Value("${calvera.review.worker.timeout:5m}") Duration maxRuntime) {
        if (maxRuntime.isZero() || maxRuntime.isNegative()) {
            throw new IllegalArgumentException("The review worker timeout must be positive");
        }
        this.reviewService = reviewService;
        this.pipeline = pipeline;
        this.maxRuntime = maxRuntime;
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        workers = Executors.newFixedThreadPool(WORKER_COUNT,
                Thread.ofVirtual().name("analyzer-worker-", 0).factory());
        tasks = Executors.newVirtualThreadPerTaskExecutor();
        leases = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().name("analyzer-leases").factory());
        for (int i = 0; i < WORKER_COUNT; i++) {
            workers.submit(this::workerLoop);
        }
    }

    private void workerLoop() {
        while (!Thread.currentThread().isInterrupted()) {
            try {
                Optional<ReviewWork> work = reviewService.claimNext();
                if (work.isPresent()) {
                    run(work.get());
                } else {
                    Thread.sleep(1000);
                }
            } catch (InterruptedException stop) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException error) {
                log.error("Review worker could not process its durable queue", error);
                try {
                    Thread.sleep(1000);
                } catch (InterruptedException stop) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private void run(ReviewWork work) throws InterruptedException {
        ScheduledFuture<?> lease = leases.scheduleAtFixedRate(() -> {
            try {
                reviewService.renewClaim(work);
            } catch (RuntimeException error) {
                log.warn("Could not renew review {} lease", work.review().id(), error);
            }
        }, LEASE_REFRESH_SECONDS, LEASE_REFRESH_SECONDS, TimeUnit.SECONDS);
        Future<?> task = tasks.submit(() -> pipeline.run(work));
        try {
            task.get(maxRuntime.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException timeout) {
            lease.cancel(false);
            try {
                reviewService.failWork(work, "The review exceeded its processing time limit. Request a new review to try again.");
            } finally {
                task.cancel(true);
            }
        } catch (ExecutionException failed) {
            log.warn("Review {} worker stopped unexpectedly", work.review().id(), failed.getCause());
            reviewService.failWork(work, "The review worker stopped before completion. Request a new review to try again.");
        } finally {
            lease.cancel(false);
            task.cancel(true);
        }
    }

    @PreDestroy
    void shutdown() {
        if (workers != null) {
            workers.shutdownNow();
            tasks.shutdownNow();
            leases.shutdownNow();
        }
    }
}
