package com.winnerx0.calvera.analyzer;

import com.winnerx0.calvera.agent.SimpleState;

import java.util.Map;

public interface AnalyzerService {

    Map<String, Object> fetchDiffNode(SimpleState state);

    Map<String, Object> embedNode(SimpleState state);

    Map<String, Object> detectBugsNode(SimpleState state);

    Map<String, Object> postReviewNode(SimpleState state);

    Map<String, Object> persistNode(SimpleState state);
}
