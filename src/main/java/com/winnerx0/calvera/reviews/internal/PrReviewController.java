package com.winnerx0.calvera.reviews.internal;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.winnerx0.calvera.common.ApiResponse;
import com.winnerx0.calvera.github.GithubConnectionService;
import com.winnerx0.calvera.github.PullRequestView;
import com.winnerx0.calvera.projects.ProjectService;
import com.winnerx0.calvera.projects.ProjectView;
import com.winnerx0.calvera.reviews.MessageView;
import com.winnerx0.calvera.reviews.PrReviewService;
import com.winnerx0.calvera.reviews.PrReviewView;
import com.winnerx0.calvera.reviews.ReviewStatus;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import reactor.core.Disposable;
import reactor.core.Disposables;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Slf4j
@RestController
@RequestMapping("/api/reviews")
@RequiredArgsConstructor
class PrReviewController {

    private final PrReviewService prReviewService;
    private final ProjectService projectService;
    private final GithubConnectionService githubConnectionService;
    private final ReviewChatService chatService;
    private final ObjectMapper objectMapper;

    private static final int MAX_QUESTION_LENGTH = 4000;

    @GetMapping
    public ResponseEntity<ApiResponse<List<PrReviewView>>> getAll(
            @RequestParam(value = "projectId", required = false) Long projectId,
            Authentication authentication) {
        Long userId = userId(authentication);
        if (projectId != null) {
            if (projectService.findById(projectId, userId).isEmpty()) {
                return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ApiResponse.error("Project not found"));
            }
            return ResponseEntity.ok(ApiResponse.ok(prReviewService.findByProjectIdAndOwner(projectId, userId)));
        }
        return ResponseEntity.ok(ApiResponse.ok(prReviewService.findAllForOwner(userId)));
    }

    @GetMapping("/{id}")
    public ResponseEntity<ApiResponse<PrReviewView>> getById(@PathVariable Long id, Authentication authentication) {
        return prReviewService.findByIdAndOwner(id, userId(authentication))
                .map(view -> ResponseEntity.ok(ApiResponse.ok(view)))
                .orElse(ResponseEntity.status(HttpStatus.NOT_FOUND).body(ApiResponse.error("Review not found")));
    }

    @GetMapping("/pulls")
    public ResponseEntity<ApiResponse<List<PullRequestView>>> listPulls(
            @RequestParam("projectId") Long projectId, Authentication authentication) {
        Long userId = userId(authentication);
        Optional<ProjectView> project = projectService.findById(projectId, userId);

        if (project.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ApiResponse.error("Project not found"));
        }

        return ResponseEntity.ok(ApiResponse.ok(
                githubConnectionService.getOpenPullRequests(userId, project.get().repositoryName())));
    }

    @PostMapping("/trigger")
    public ResponseEntity<ApiResponse<PrReviewView>> trigger(@RequestBody TriggerReviewRequest request, Authentication authentication) {

        if (request.projectId() == null || request.prNumber() <= 0) {
            return ResponseEntity.badRequest().body(ApiResponse.error("Project and pull request are required"));
        }
        Long userId = userId(authentication);
        Optional<ProjectView> project = projectService.findById(request.projectId(), userId);

        if (project.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ApiResponse.error("Project not found"));
        }

        String repositoryFullName = project.get().repositoryName();
        Optional<PullRequestView> pr = githubConnectionService.getPullRequest(userId, repositoryFullName, request.prNumber());

        if (pr.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ApiResponse.error("Pull request not found"));
        }

        PullRequestView view = pr.get();
        if (view.headSha() == null || view.baseSha() == null) {
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(ApiResponse.error("GitHub did not return the pull request revision"));
        }
        String deliveryId = "manual:" + UUID.randomUUID();

        PrReviewView saved = prReviewService.save(
                deliveryId,
                repositoryFullName,
                view.number(),
                view.title(),
                "manual",
                view.headSha(),
                view.baseSha(),
                null,
                project.get().id());

        log.info("Manually queued PR review {} for {}#{}", saved.id(), repositoryFullName, view.number());

        return ResponseEntity.status(HttpStatus.ACCEPTED).body(ApiResponse.ok(saved));
    }

    @GetMapping("/{id}/messages")
    public ResponseEntity<ApiResponse<List<MessageView>>> getMessages(
            @PathVariable Long id, Authentication authentication) {
        return prReviewService.findByIdAndOwner(id, userId(authentication))
                .map(r -> ResponseEntity.ok(ApiResponse.ok(prReviewService.findMessages(id))))
                .orElse(ResponseEntity.status(HttpStatus.NOT_FOUND).body(ApiResponse.error("Review not found")));
    }

    @PostMapping("/{id}/chat")
    public ResponseEntity<ApiResponse<Map<String, String>>> chat(
            @PathVariable Long id,
            @RequestBody ChatRequest request,
            Authentication authentication) {
        if (!validQuestion(request.question())) {
            return ResponseEntity.badRequest().body(ApiResponse.error(questionError()));
        }
        Optional<PrReviewView> review = prReviewService.findByIdAndOwner(id, userId(authentication));
        if (review.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(ApiResponse.error("Review not found"));
        }
        if (review.get().status() != ReviewStatus.DONE) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(ApiResponse.error("Analysis must complete before you can chat."));
        }
        return ResponseEntity.ok(ApiResponse.ok(Map.of("answer", chatService.answer(review.get(), request.question().strip()))));
    }

    @GetMapping(value = "/{id}/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter chatStream(@PathVariable Long id, @RequestParam("question") String question, Authentication authentication) {
        SseEmitter emitter = new SseEmitter(Duration.ofMinutes(3).toMillis());
        if (!validQuestion(question)) {
            finishStream(emitter, "error", questionError());
            return emitter;
        }

        Optional<PrReviewView> review = prReviewService.findByIdAndOwner(id, userId(authentication));
        if (review.isEmpty()) {
            finishStream(emitter, "error", "Review not found");
            return emitter;
        }
        if (review.get().status() != ReviewStatus.DONE) {
            finishStream(emitter, "error", "Analysis must complete before you can chat.");
            return emitter;
        }

        Disposable.Swap subscription = Disposables.swap();
        emitter.onCompletion(subscription::dispose);
        emitter.onError(error -> subscription.dispose());
        emitter.onTimeout(() -> {
            subscription.dispose();
            finishStream(emitter, "error", "The chat response timed out. Try again.");
        });

        subscription.update(chatService.streamAnswer(review.get(), question.strip()).subscribe(
                token -> {
                    try {
                        String json = objectMapper.writeValueAsString(token);
                        emitter.send(SseEmitter.event().name("token").data(json));
                    } catch (IOException e) {
                        subscription.dispose();
                        emitter.completeWithError(e);
                    } catch (IllegalStateException closed) {
                        subscription.dispose();
                    }
                },
                error -> {
                    log.warn("Chat response failed for review {}", id);
                    finishStream(emitter, "error", "Calvera could not finish the chat response. Try again.");
                },
                () -> finishStream(emitter, "done", "")));
        return emitter;
    }

    private void finishStream(SseEmitter emitter, String event, String message) {
        try {
            emitter.send(SseEmitter.event().name(event).data(message));
            emitter.complete();
        } catch (IOException error) {
            emitter.completeWithError(error);
        } catch (IllegalStateException closed) {
            // The connection closed before the terminal event could be sent.
        }
    }

    private boolean validQuestion(String question) {
        return question != null && !question.isBlank() && question.strip().length() <= MAX_QUESTION_LENGTH;
    }

    private String questionError() {
        return "Question must contain 1 to " + MAX_QUESTION_LENGTH + " characters.";
    }

    private Long userId(Authentication authentication) {
        return Long.parseLong(authentication.getName());
    }

    record ChatRequest(String question) {}
}
