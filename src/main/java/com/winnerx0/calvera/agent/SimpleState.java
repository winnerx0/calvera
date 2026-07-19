package com.winnerx0.calvera.agent;

import com.winnerx0.calvera.reviews.BugFinding;
import com.winnerx0.calvera.reviews.PrReviewView;
import org.bsc.langgraph4j.state.AgentState;
import org.bsc.langgraph4j.state.Channel;

import java.util.List;
import java.util.Map;
import java.util.Optional;

public class SimpleState extends AgentState {

    public static final String REVIEW_ID = "reviewId";
    public static final String REVIEW = "review";
    public static final String ACCESS_TOKEN = "accessToken";
    public static final String DIFF = "diff";
    public static final String SUMMARY = "summary";
    public static final String FINDINGS = "findings";
    public static final String GITHUB_REVIEW_ID = "githubReviewId";

    public static final Map<String, Channel<?>> SCHEMA = Map.of();

    public SimpleState(Map<String, Object> initData) {
        super(initData);
    }

    public Long reviewId() {
        return this.<Long>value(REVIEW_ID).orElseThrow(() -> new IllegalStateException("reviewId missing"));
    }

    public PrReviewView review() {
        return this.<PrReviewView>value(REVIEW).orElseThrow(() -> new IllegalStateException("review missing"));
    }

    public String accessToken() {
        return this.<String>value(ACCESS_TOKEN).orElseThrow(() -> new IllegalStateException("accessToken missing"));
    }

    public String diff() {
        return this.<String>value(DIFF).orElseThrow(() -> new IllegalStateException("diff missing"));
    }

    public String summary() {
        return this.<String>value(SUMMARY).orElse("");
    }

    @SuppressWarnings("unchecked")
    public List<BugFinding> findings() {
        return this.<List<BugFinding>>value(FINDINGS).orElse(List.of());
    }

    public Optional<Long> githubReviewId() {
        return this.value(GITHUB_REVIEW_ID);
    }
}
