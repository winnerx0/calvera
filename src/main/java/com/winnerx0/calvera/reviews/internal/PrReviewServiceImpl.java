package com.winnerx0.calvera.reviews.internal;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.winnerx0.calvera.reviews.BugFinding;
import com.winnerx0.calvera.reviews.EmbeddingChunk;
import com.winnerx0.calvera.reviews.MessageView;
import com.winnerx0.calvera.reviews.PrReviewService;
import com.winnerx0.calvera.reviews.PrReviewView;
import com.winnerx0.calvera.reviews.PublicationStatus;
import com.winnerx0.calvera.reviews.ReviewStatus;
import com.winnerx0.calvera.reviews.ReviewWork;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
class PrReviewServiceImpl implements PrReviewService {

    private static final TypeReference<List<BugFinding>> FINDINGS_TYPE = new TypeReference<>() {};
    private static final Duration LEASE_DURATION = Duration.ofMinutes(2);
    private static final String UNCONFIRMED_PUBLICATION = "GitHub publication could not be confirmed. Check the pull request before requesting another review.";

    private final PrReviewRepository repository;
    private final EmbeddingRepository embeddingRepository;
    private final MessageRepository messageRepository;
    private final ObjectMapper objectMapper;

    @Override
    @Transactional
    public PrReviewView save(String deliveryId, String repositoryFullName, int prNumber,
                             String prTitle, String action, String headSha, String baseSha,
                             String rawPayload, Long projectId) {
        PrReview entity = new PrReview();
        entity.setDeliveryId(deliveryId);
        entity.setRepositoryFullName(repositoryFullName);
        entity.setPrNumber(prNumber);
        entity.setPrTitle(prTitle);
        entity.setAction(action);
        entity.setHeadSha(headSha);
        entity.setBaseSha(baseSha);
        entity.setRawPayload(rawPayload);
        entity.setProjectId(projectId);
        return toView(repository.save(entity));
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<PrReviewView> findByIdAndOwner(Long id, Long userId) {
        return repository.findByIdAndOwner(id, userId).map(this::toView);
    }

    @Override
    @Transactional(readOnly = true)
    public List<PrReviewView> findAllForOwner(Long userId) {
        return repository.findAllForOwner(userId).stream().map(this::toView).toList();
    }

    @Override
    @Transactional(readOnly = true)
    public List<PrReviewView> findByProjectIdAndOwner(Long projectId, Long userId) {
        return repository.findByProjectIdAndOwner(projectId, userId).stream().map(this::toView).toList();
    }

    @Override
    @Transactional
    public Optional<ReviewWork> claimNext() {
        Instant now = Instant.now();
        return repository.lockNextAvailable(now).flatMap(review -> {
            if (review.getPublicationStatus() == PublicationStatus.PUBLISHING) {
                finishPublication(review, PublicationStatus.UNKNOWN, null, UNCONFIRMED_PUBLICATION);
                return Optional.empty();
            }
            if (review.getStatus() != ReviewStatus.DONE) {
                review.setStatus(ReviewStatus.ANALYZING);
            }
            review.setClaimToken(UUID.randomUUID());
            review.setLeaseUntil(now.plus(LEASE_DURATION));
            return Optional.of(new ReviewWork(toView(review), review.getClaimToken()));
        });
    }

    @Override
    @Transactional
    public boolean renewClaim(ReviewWork work) {
        Instant now = Instant.now();
        return repository.renewClaim(work.review().id(), work.claimToken(), now, now.plus(LEASE_DURATION)) != 0;
    }

    @Override
    @Transactional
    public boolean saveAnalysis(ReviewWork work, String summary, List<BugFinding> findings, List<EmbeddingChunk> chunks) {
        return activeClaim(work).filter(review -> review.getStatus() == ReviewStatus.ANALYZING).map(review -> {
            embeddingRepository.deleteForReview(review.getId());
            List<Embedding> entities = chunks.stream().map(chunk -> {
                Embedding embedding = new Embedding();
                embedding.setContent(chunk.content());
                embedding.setEmbedding(chunk.vector());
                embedding.setPrReview(review);
                return embedding;
            }).toList();
            embeddingRepository.saveAll(entities);
            review.setSummary(summary);
            review.setFindings(writeFindings(findings));
            review.setStatus(ReviewStatus.DONE);
            return true;
        }).orElse(false);
    }

    @Override
    @Transactional
    public boolean beginPublication(ReviewWork work) {
        return activeClaim(work).filter(review -> review.getStatus() == ReviewStatus.DONE
                && review.getPublicationStatus() == PublicationStatus.PENDING).map(review -> {
                    review.setPublicationStatus(PublicationStatus.PUBLISHING);
                    return true;
                }).orElse(false);
    }

    @Override
    @Transactional
    public void finishPublication(ReviewWork work, PublicationStatus status, Long githubReviewId, String error) {
        activeClaim(work).ifPresent(review -> finishPublication(review, status, githubReviewId, error));
    }

    @Override
    @Transactional
    public void failWork(ReviewWork work, String reason) {
        activeClaim(work).ifPresent(review -> {
            if (review.getPublicationStatus() == PublicationStatus.PUBLISHING) {
                finishPublication(review, PublicationStatus.UNKNOWN, null, UNCONFIRMED_PUBLICATION);
            } else if (review.getStatus() == ReviewStatus.DONE) {
                finishPublication(review, PublicationStatus.FAILED, null, reason);
            } else {
                review.setStatus(ReviewStatus.FAILED);
                review.setFailureReason(reason);
                finishPublication(review, PublicationStatus.FAILED, null, null);
            }
        });
    }

    private Optional<PrReview> activeClaim(ReviewWork work) {
        return repository.lockActiveClaim(work.review().id(), work.claimToken(), Instant.now());
    }

    private void finishPublication(PrReview review, PublicationStatus status, Long githubReviewId, String error) {
        review.setPublicationStatus(status);
        review.setGithubReviewId(githubReviewId);
        review.setPublicationError(error);
        review.setClaimToken(null);
        review.setLeaseUntil(null);
    }

    @Override
    @Transactional(readOnly = true)
    public List<MessageView> findMessages(Long reviewId) {
        return messageRepository.findByPrReviewIdOrderByCreatedAtAscIdAsc(reviewId)
                .stream().map(this::toMessageView).toList();
    }

    private MessageView toMessageView(Message m) {
        return new MessageView(m.getId(), m.getPrReviewId(), m.getRole(), m.getContent(), m.getCreatedAt());
    }

    private String writeFindings(List<BugFinding> findings) {
        if (findings == null || findings.isEmpty()) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(findings);
        } catch (Exception e) {
            throw new IllegalStateException("Could not save the review findings", e);
        }
    }

    private List<BugFinding> readFindings(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(json, FINDINGS_TYPE);
        } catch (Exception e) {
            log.warn("Failed to deserialize findings: {}", e.getMessage());
            return List.of();
        }
    }

    private PrReviewView toView(PrReview e) {
        return new PrReviewView(
                e.getId(), e.getDeliveryId(), e.getRepositoryFullName(),
                e.getPrNumber(), e.getPrTitle(), e.getAction(),
                e.getHeadSha(), e.getBaseSha(), e.getStatus(),
                e.getSummary(), readFindings(e.getFindings()), e.getGithubReviewId(),
                e.getProjectId(), e.getCreatedAt(), e.getUpdatedAt(), e.getPublicationStatus(),
                e.getFailureReason(), e.getPublicationError());
    }
}
