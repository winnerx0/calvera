package com.winnerx0.calvera.agent;

import com.winnerx0.calvera.analyzer.AnalyzerService;
import com.winnerx0.calvera.reviews.PrReviewService;
import lombok.extern.slf4j.Slf4j;
import org.bsc.langgraph4j.CompiledGraph;
import org.bsc.langgraph4j.GraphStateException;
import org.bsc.langgraph4j.StateGraph;
import org.springframework.stereotype.Component;

import java.util.Map;

import static org.bsc.langgraph4j.StateGraph.END;
import static org.bsc.langgraph4j.StateGraph.START;
import static org.bsc.langgraph4j.action.AsyncNodeAction.node_async;

@Slf4j
@Component
public class SimpleGraph {

    private final PrReviewService prReviewService;
    private final CompiledGraph<SimpleState> graph;

    public SimpleGraph(AnalyzerService analyzer, PrReviewService prReviewService) throws GraphStateException {
        this.prReviewService = prReviewService;
        this.graph = new StateGraph<>(SimpleState.SCHEMA, SimpleState::new)
                .addNode("fetchDiff",  node_async(analyzer::fetchDiffNode))
                .addNode("embed",      node_async(analyzer::embedNode))
                .addNode("detectBugs", node_async(analyzer::detectBugsNode))
                .addNode("postReview", node_async(analyzer::postReviewNode))
                .addNode("persist",    node_async(analyzer::persistNode))
                .addEdge(START,        "fetchDiff")
                .addEdge("fetchDiff",  "embed")
                .addEdge("embed",      "detectBugs")
                .addEdge("detectBugs", "postReview")
                .addEdge("postReview", "persist")
                .addEdge("persist",    END)
                .compile();
    }

    public void run(Long reviewId) {
        log.info("Starting analysis graph for PR review {}", reviewId);
        try {
            graph.invoke(Map.of(SimpleState.REVIEW_ID, reviewId));
            log.info("Analysis graph complete for PR review {}", reviewId);
        } catch (Exception e) {
            log.error("Analysis graph failed for PR review {}: {}", reviewId, e.getMessage(), e);
            prReviewService.updateStatusFailed(reviewId);
        }
    }
}
