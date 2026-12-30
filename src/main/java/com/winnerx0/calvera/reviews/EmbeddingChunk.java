package com.winnerx0.calvera.reviews;

import java.io.Serializable;

public record EmbeddingChunk(String content, float[] vector) implements Serializable {}
