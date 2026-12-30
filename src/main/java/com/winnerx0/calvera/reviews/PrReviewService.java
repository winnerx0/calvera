package com.winnerx0.calvera.reviews;

import java.util.List;
import java.util.Optional;

public interface PrReviewService {

    PrReviewView save(String deliveryId,
                      String repositoryFullName,
                      int prNumber,
                      String prTitle,
                      String action,
                      String headSha,
                      String baseSha,
                      String rawPayload,
                      Long projectId);

    Optional<PrReviewView> findByIdAndOwner(Long id, Long userId);

    List<PrReviewView> findAllForOwner(Long userId);

    List<PrReviewView> findByProjectIdAndOwner(Long projectId, Long userId);

    Optional<ReviewWork> claimNext();

    boolean renewClaim(ReviewWork work);

    boolean saveAnalysis(ReviewWork work, String summary, List<BugFinding> findings, List<EmbeddingChunk> chunks);

    boolean beginPublication(ReviewWork work);

    void finishPublication(ReviewWork work, PublicationStatus status, Long githubReviewId, String error);

    void failWork(ReviewWork work, String reason);

    List<MessageView> findMessages(Long reviewId);
}
