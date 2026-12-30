package com.winnerx0.calvera.analyzer.internal;

import com.winnerx0.calvera.reviews.BugFinding;
import com.winnerx0.calvera.reviews.EmbeddingChunk;
import com.winnerx0.calvera.reviews.PrReviewView;
import org.bsc.langgraph4j.state.AgentState;

import java.util.List;
import java.util.Map;

class SimpleState extends AgentState {

    static final String REVIEW = "review";
    static final String ACCESS_TOKEN = "accessToken";
    static final String DIFF = "diff";
    static final String SUMMARY = "summary";
    static final String FINDINGS = "findings";
    static final String CHUNKS = "chunks";

    SimpleState(Map<String, Object> initData) {
        super(initData);
    }

    PrReviewView review() {
        return this.<PrReviewView>value(REVIEW).orElseThrow();
    }

    String accessToken() {
        return this.<String>value(ACCESS_TOKEN).orElseThrow();
    }

    GitHubPullRequestClient.PrDiff diff() {
        return this.<GitHubPullRequestClient.PrDiff>value(DIFF).orElseThrow();
    }

    String summary() {
        return this.<String>value(SUMMARY).orElseThrow();
    }

    List<BugFinding> findings() {
        return this.<List<BugFinding>>value(FINDINGS).orElseThrow();
    }

    List<EmbeddingChunk> chunks() {
        return this.<List<EmbeddingChunk>>value(CHUNKS).orElseThrow();
    }
}
