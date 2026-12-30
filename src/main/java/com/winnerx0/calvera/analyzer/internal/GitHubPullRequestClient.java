package com.winnerx0.calvera.analyzer.internal;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.winnerx0.calvera.reviews.BugFinding;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Component
@RequiredArgsConstructor
class GitHubPullRequestClient {

    private static final int MAX_DIFF_CHARS = 30_000;

    private final RestClient githubRestClient;

    PrRevision fetchRevision(String repoFullName, int prNumber, String accessToken) {
        String[] parts = repoFullName.split("/");
        GithubPullRequest response = githubRestClient.get()
                .uri("/repos/{owner}/{repo}/pulls/{number}", parts[0], parts[1], prNumber)
                .headers(headers -> headers.setBearerAuth(accessToken))
                .retrieve()
                .body(GithubPullRequest.class);
        if (response == null || response.head() == null || response.base() == null) {
            throw new IllegalStateException("GitHub did not return the pull request revision");
        }
        return new PrRevision(response.head().sha(), response.base().sha());
    }

    PrDiff fetchDiff(String repoFullName, int prNumber, String accessToken) {
        String[] parts = repoFullName.split("/");
        String diff = githubRestClient.get()
                .uri("/repos/{owner}/{repo}/pulls/{number}", parts[0], parts[1], prNumber)
                .headers(headers -> {
                    headers.setBearerAuth(accessToken);
                    headers.set(HttpHeaders.ACCEPT, "application/vnd.github.diff");
                })
                .retrieve()
                .body(String.class);
        if (diff == null) {
            return new PrDiff("", false);
        }
        if (diff.length() <= MAX_DIFF_CHARS) {
            return new PrDiff(diff, false);
        }
        int lastCompleteLine = diff.lastIndexOf('\n', MAX_DIFF_CHARS);
        return new PrDiff(diff.substring(0, lastCompleteLine >= 0 ? lastCompleteLine + 1 : MAX_DIFF_CHARS), true);
    }

    /** GitHub exposes up to 3,000 changed files per pull request. */
    List<PrFile> fetchFiles(String repoFullName, int prNumber, String accessToken) {
        String[] parts = repoFullName.split("/");
        List<PrFile> files = new ArrayList<>();
        for (int page = 1; page <= 30; page++) {
            PrFile[] batch = githubRestClient.get()
                    .uri("/repos/{owner}/{repo}/pulls/{number}/files?per_page=100&page={page}",
                            parts[0], parts[1], prNumber, page)
                    .headers(headers -> headers.setBearerAuth(accessToken))
                    .retrieve()
                    .body(PrFile[].class);
            if (batch == null) {
                break;
            }
            files.addAll(List.of(batch));
            if (batch.length < 100) {
                break;
            }
        }
        return files;
    }

    Long postReview(String repoFullName, int prNumber, String headSha,
                    List<BugFinding> findings, String summary, List<PrFile> files, String accessToken) {
        Map<String, Set<Integer>> commentable = new HashMap<>();
        for (PrFile f : files) {
            if (f.patch() != null) {
                commentable.put(f.filename(), commentableLines(f.patch()));
            }
        }

        List<Map<String, Object>> comments = new ArrayList<>();
        List<BugFinding> unmapped = new ArrayList<>();
        for (BugFinding finding : findings) {
            Set<Integer> lines = commentable.get(finding.file());
            if (lines != null && lines.contains(finding.startLine())) {
                Map<String, Object> comment = new HashMap<>();
                comment.put("path", finding.file());
                comment.put("line", finding.startLine());
                comment.put("side", "RIGHT");
                comment.put("body", commentBody(finding));
                comments.add(comment);
            } else {
                unmapped.add(finding);
            }
        }

        Map<String, Object> body = new HashMap<>();
        body.put("commit_id", headSha);
        body.put("event", "COMMENT");
        body.put("body", reviewBody(summary, unmapped));
        if (!comments.isEmpty()) {
            body.put("comments", comments);
        }

        String[] parts = repoFullName.split("/");
        ReviewResponse response = githubRestClient.post()
                .uri("/repos/{owner}/{repo}/pulls/{number}/reviews", parts[0], parts[1], prNumber)
                .headers(headers -> headers.setBearerAuth(accessToken))
                .body(body)
                .retrieve()
                .body(ReviewResponse.class);

        return response == null ? null : response.id();
    }

    /** New-file (RIGHT side) line numbers that appear in the patch and can carry inline comments. */
    private Set<Integer> commentableLines(String patch) {
        Set<Integer> lines = new HashSet<>();
        int newLine = 0;
        for (String line : patch.split("\n", -1)) {
            if (line.startsWith("@@ ")) {
                // @@ -a,b +c,d @@
                int plus = line.indexOf('+');
                int space = line.indexOf(' ', plus);
                if (plus >= 0 && space > plus) {
                    String range = line.substring(plus + 1, space);
                    String start = range.contains(",") ? range.substring(0, range.indexOf(',')) : range;
                    try {
                        newLine = Integer.parseInt(start.trim());
                    } catch (NumberFormatException ignored) {
                        newLine = 0;
                    }
                }
            } else if (newLine > 0 && (line.startsWith("+") || line.startsWith(" "))) {
                lines.add(newLine);
                newLine++;
            }
        }
        return lines;
    }

    private String commentBody(BugFinding f) {
        StringBuilder sb = new StringBuilder();
        sb.append("**[").append(f.severity()).append("] ").append(f.title()).append("**\n\n")
                .append(f.description());
        if (f.suggestion() != null && !f.suggestion().isBlank()) {
            sb.append("\n\n").append(f.suggestion());
        }
        return sb.toString();
    }

    private String reviewBody(String summary, List<BugFinding> unmapped) {
        StringBuilder sb = new StringBuilder("## Calvera PR review\n\n");
        if (summary != null && !summary.isBlank()) {
            sb.append(summary).append("\n\n");
        }
        if (!unmapped.isEmpty()) {
            sb.append("### Additional findings\n\n");
            for (BugFinding f : unmapped) {
                sb.append("- **[").append(f.severity()).append("] ")
                        .append(f.file()).append(":").append(f.startLine()).append("** — ")
                        .append(f.title()).append(" — ").append(f.description()).append("\n");
            }
        }
        return sb.toString();
    }

    record PrDiff(String text, boolean truncated) implements Serializable {}

    record PrRevision(String headSha, String baseSha) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record GithubPullRequest(Ref head, Ref base) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    private record Ref(String sha) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record PrFile(String filename, String patch, String status) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record ReviewResponse(Long id) {
    }
}
