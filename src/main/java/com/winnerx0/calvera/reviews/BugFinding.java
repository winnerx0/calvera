package com.winnerx0.calvera.reviews;

import java.io.Serializable;

public record BugFinding(
        String file,
        int startLine,
        int endLine,
        String severity,
        String category,
        String title,
        String description,
        String suggestion
) implements Serializable {}
