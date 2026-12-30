package com.winnerx0.calvera.reviews.internal;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.domain.Pageable;

import java.util.List;

interface MessageRepository extends JpaRepository<Message, Long> {

    List<Message> findByPrReviewIdOrderByCreatedAtAscIdAsc(Long prReviewId);

    List<Message> findByPrReviewIdOrderByCreatedAtDescIdDesc(Long prReviewId, Pageable pageable);
}
