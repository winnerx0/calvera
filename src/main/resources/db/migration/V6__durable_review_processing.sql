ALTER TABLE pr_reviews
    ADD COLUMN publication_status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
    ADD COLUMN failure_reason TEXT,
    ADD COLUMN publication_error TEXT,
    ADD COLUMN claim_token UUID,
    ADD COLUMN lease_until TIMESTAMPTZ;

UPDATE pr_reviews SET publication_status = 'PUBLISHED' WHERE github_review_id IS NOT NULL;

UPDATE pr_reviews
SET publication_status = 'UNKNOWN',
    publication_error = 'GitHub publication could not be confirmed for this review.'
WHERE status = 'DONE' AND github_review_id IS NULL;

UPDATE pr_reviews
SET status = 'FAILED',
    publication_status = 'UNKNOWN',
    failure_reason = 'Analysis was interrupted. Request a new review to try again.',
    publication_error = 'GitHub publication could not be confirmed for this review.'
WHERE status = 'ANALYZING';

UPDATE pr_reviews
SET publication_status = 'UNKNOWN',
    publication_error = 'GitHub publication could not be confirmed for this review.'
WHERE status = 'FAILED' AND github_review_id IS NULL AND publication_status = 'PENDING';

CREATE INDEX pr_reviews_pending_work ON pr_reviews (id)
WHERE publication_status IN ('PENDING', 'PUBLISHING')
    AND status IN ('PENDING', 'ANALYZING', 'DONE');
