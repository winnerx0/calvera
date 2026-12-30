package com.winnerx0.calvera.analyzer.internal;

import com.winnerx0.calvera.github.GithubConnectionService;
import com.winnerx0.calvera.projects.ProjectService;
import com.winnerx0.calvera.reviews.BugFinding;
import com.winnerx0.calvera.reviews.EmbeddingChunk;
import com.winnerx0.calvera.reviews.PrReviewService;
import com.winnerx0.calvera.reviews.PrReviewView;
import com.winnerx0.calvera.reviews.PublicationStatus;
import com.winnerx0.calvera.reviews.ReviewStatus;
import com.winnerx0.calvera.reviews.ReviewWork;
import lombok.extern.slf4j.Slf4j;
import org.bsc.langgraph4j.CompiledGraph;
import org.bsc.langgraph4j.GraphStateException;
import org.bsc.langgraph4j.StateGraph;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientResponseException;

import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.bsc.langgraph4j.StateGraph.END;
import static org.bsc.langgraph4j.StateGraph.START;
import static org.bsc.langgraph4j.action.AsyncNodeAction.node_async;

@Slf4j
@Component
class AnalysisPipeline {

    private static final String REVISION_CHANGED = "The pull request changed after this review was requested. Request a new review for the latest revision.";
    private static final String PUBLICATION_UNKNOWN = "GitHub publication could not be confirmed. Check the pull request before requesting another review.";

    private final PrReviewService reviews;
    private final ProjectService projects;
    private final GithubConnectionService github;
    private final GitHubPullRequestClient prClient;
    private final OpenAiClient ai;
    private final CompiledGraph<SimpleState> graph;

    AnalysisPipeline(PrReviewService reviews, ProjectService projects, GithubConnectionService github,
                     GitHubPullRequestClient prClient, OpenAiClient ai) throws GraphStateException {
        this.reviews = reviews;
        this.projects = projects;
        this.github = github;
        this.prClient = prClient;
        this.ai = ai;
        this.graph = new StateGraph<>(Map.of(), SimpleState::new)
                .addNode("fetchDiff", node_async(this::fetchDiff))
                .addNode("detectBugs", node_async(this::detectBugs))
                .addNode("embed", node_async(this::embed))
                .addEdge(START, "fetchDiff")
                .addEdge("fetchDiff", "detectBugs")
                .addEdge("detectBugs", "embed")
                .addEdge("embed", END)
                .compile();
    }

    void run(ReviewWork work) {
        PrReviewView review = work.review();
        try {
            long owner = projects.findOwnerUserId(review.projectId())
                    .orElseThrow(() -> new ReviewFailure("The project is no longer available."));
            String token = github.findAccessToken(owner)
                    .orElseThrow(() -> new ReviewFailure("The GitHub connection is unavailable. Sign in again and request a new review."));

            String summary = review.summary();
            List<BugFinding> findings = review.findings();
            if (review.status() != ReviewStatus.DONE) {
                SimpleState analysis = graph.invoke(Map.of(SimpleState.REVIEW, review, SimpleState.ACCESS_TOKEN, token))
                        .orElseThrow(() -> new IllegalStateException("Analysis completed without graph state"));
                summary = analysis.summary();
                findings = analysis.findings();
                if (!reviews.saveAnalysis(work, summary, findings, analysis.chunks())) {
                    return;
                }
            }
            publish(work, token, summary, findings);
        } catch (RuntimeException error) {
            if (Thread.currentThread().isInterrupted()) {
                return;
            }
            String reason = userFacingFailure(error);
            log.warn("Review {} stopped: {}", review.id(), reason);
            reviews.failWork(work, reason);
        }
    }

    private Map<String, Object> fetchDiff(SimpleState state) {
        PrReviewView review = state.review();
        String token = state.accessToken();
        requireRequestedRevision(prClient.fetchRevision(review.repositoryFullName(), review.prNumber(), token), review);
        GitHubPullRequestClient.PrDiff diff = prClient.fetchDiff(review.repositoryFullName(), review.prNumber(), token);
        requireRequestedRevision(prClient.fetchRevision(review.repositoryFullName(), review.prNumber(), token), review);
        return Map.of(SimpleState.DIFF, diff);
    }

    private Map<String, Object> detectBugs(SimpleState state) {
        GitHubPullRequestClient.PrDiff diff = state.diff();
        OpenAiClient.BugReport report = diff.text().isBlank()
                ? new OpenAiClient.BugReport("GitHub returned no textual changes to analyze.", List.of())
                : ai.detectBugs(state.review().prTitle(), diff.text());
        String summary = report.summary() == null ? "" : report.summary();
        if (diff.truncated()) {
            summary = summary + "\n\nCalvera reviewed the first 30,000 characters of this diff. Later changes were outside the analysis.";
        }
        return Map.of(SimpleState.SUMMARY, summary.strip(), SimpleState.FINDINGS, report.findings());
    }

    private Map<String, Object> embed(SimpleState state) {
        List<EmbeddingChunk> chunks = state.diff().text().isBlank()
                ? List.of()
                : ai.embedDiff(state.diff().text()).stream()
                        .map(chunk -> new EmbeddingChunk(chunk.text(), chunk.embeddings()))
                        .toList();
        return Map.of(SimpleState.CHUNKS, chunks);
    }

    private void publish(ReviewWork work, String token, String summary, List<BugFinding> findings) {
        PrReviewView review = work.review();
        requireRequestedRevision(prClient.fetchRevision(review.repositoryFullName(), review.prNumber(), token), review);
        List<GitHubPullRequestClient.PrFile> files = findings.isEmpty() ? List.of()
                : prClient.fetchFiles(review.repositoryFullName(), review.prNumber(), token);
        requireRequestedRevision(prClient.fetchRevision(review.repositoryFullName(), review.prNumber(), token), review);
        if (!reviews.beginPublication(work)) {
            return;
        }

        Long githubReviewId;
        try {
            githubReviewId = prClient.postReview(review.repositoryFullName(), review.prNumber(), review.headSha(),
                    findings, summary, files, token);
        } catch (RestClientResponseException error) {
            int status = error.getStatusCode().value();
            if (error.getStatusCode().is4xxClientError() && status != 408) {
                reviews.finishPublication(work, PublicationStatus.FAILED, null,
                        "GitHub rejected the review (HTTP " + status + ").");
            } else {
                reviews.finishPublication(work, PublicationStatus.UNKNOWN, null, PUBLICATION_UNKNOWN);
            }
            return;
        } catch (RuntimeException error) {
            if (!Thread.currentThread().isInterrupted()) {
                reviews.finishPublication(work, PublicationStatus.UNKNOWN, null, PUBLICATION_UNKNOWN);
            }
            return;
        }
        if (githubReviewId == null) {
            reviews.finishPublication(work, PublicationStatus.UNKNOWN, null, PUBLICATION_UNKNOWN);
        } else {
            reviews.finishPublication(work, PublicationStatus.PUBLISHED, githubReviewId, null);
        }
    }

    private void requireRequestedRevision(GitHubPullRequestClient.PrRevision revision, PrReviewView review) {
        if (review.headSha() == null || review.baseSha() == null
                || !Objects.equals(review.headSha(), revision.headSha())
                || !Objects.equals(review.baseSha(), revision.baseSha())) {
            throw new ReviewFailure(REVISION_CHANGED);
        }
    }

    private String userFacingFailure(Throwable error) {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof ReviewFailure failure) {
                return failure.getMessage();
            }
        }
        if (error instanceof RestClientResponseException response) {
            return "GitHub could not provide the requested pull request data (HTTP " + response.getStatusCode().value() + ").";
        }
        return "Calvera could not complete this review. Request a new review to try again.";
    }

    private static class ReviewFailure extends RuntimeException {
        ReviewFailure(String message) {
            super(message);
        }
    }
}
