package com.winnerx0.calvera.analyzer.internal;

import com.winnerx0.calvera.agent.SimpleState;
import com.winnerx0.calvera.analyzer.AnalyzerService;
import com.winnerx0.calvera.github.GithubConnectionService;
import com.winnerx0.calvera.projects.ProjectService;
import com.winnerx0.calvera.reviews.EmbeddingChunk;
import com.winnerx0.calvera.reviews.PrReviewService;
import com.winnerx0.calvera.reviews.PrReviewView;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.Optional;

@Slf4j
@Service
@RequiredArgsConstructor
class AnalyzerServiceImpl implements AnalyzerService {

    private final PrReviewService prReviewService;
    private final ProjectService projectService;
    private final GithubConnectionService githubConnectionService;
    private final GitHubPullRequestClient prClient;
    private final OpenAiClient openAiClient;

    @Override
    public Map<String, Object> fetchDiffNode(SimpleState state) {
        Long reviewId = state.reviewId();
        prReviewService.updateStatusAnalyzing(reviewId);

        PrReviewView review = prReviewService.findById(reviewId)
                .orElseThrow(() -> new IllegalStateException("PrReview not found: " + reviewId));

        String accessToken = projectService.findOwnerUserId(review.projectId())
                .flatMap(githubConnectionService::findAccessToken)
                .orElseThrow(() -> new IllegalStateException(
                        "No GitHub access token found for project " + review.projectId()));

        String diff = prClient.fetchDiff(review.repositoryFullName(), review.prNumber(), accessToken)
                .orElseThrow(() -> new IllegalStateException(
                        "Could not fetch diff for " + review.repositoryFullName() + "#" + review.prNumber()));

        return Map.of(
                SimpleState.REVIEW, review,
                SimpleState.ACCESS_TOKEN, accessToken,
                SimpleState.DIFF, diff);
    }

    @Override
    public Map<String, Object> embedNode(SimpleState state) {
        List<EmbeddingChunk> chunks = openAiClient.embedDiff(state.diff()).stream()
                .map(e -> new EmbeddingChunk(e.text(), e.embeddings()))
                .toList();
        prReviewService.saveEmbeddings(state.reviewId(), chunks);
        return Map.of();
    }

    @Override
    public Map<String, Object> detectBugsNode(SimpleState state) {
        PrReviewView review = state.review();
        OpenAiClient.BugReport report = openAiClient.detectBugs(review.prTitle(), state.diff());
        return Map.of(
                SimpleState.SUMMARY, report.summary() == null ? "" : report.summary(),
                SimpleState.FINDINGS, report.findings());
    }

    /** Posting to GitHub is best-effort: a failure here must not fail the stored analysis. */
    @Override
    public Map<String, Object> postReviewNode(SimpleState state) {
        PrReviewView review = state.review();
        try {
            List<GitHubPullRequestClient.PrFile> files =
                    prClient.fetchFiles(review.repositoryFullName(), review.prNumber(), state.accessToken());
            Optional<Long> id = prClient.postReview(
                    review.repositoryFullName(), review.prNumber(), review.headSha(),
                    state.findings(), state.summary(), files, state.accessToken());
            return id.<Map<String, Object>>map(i -> Map.of(SimpleState.GITHUB_REVIEW_ID, i))
                    .orElse(Map.of());
        } catch (Exception e) {
            log.warn("Failed to post GitHub review for PR review {}: {}", review.id(), e.getMessage());
            return Map.of();
        }
    }

    @Override
    public Map<String, Object> persistNode(SimpleState state) {
        prReviewService.updateStatusDone(
                state.reviewId(),
                state.summary(),
                state.findings(),
                state.githubReviewId().orElse(null));
        log.info("Analysis persisted for PR review {} ({} findings, github review {})",
                state.reviewId(), state.findings().size(), state.githubReviewId().orElse(null));
        return Map.of();
    }
}
