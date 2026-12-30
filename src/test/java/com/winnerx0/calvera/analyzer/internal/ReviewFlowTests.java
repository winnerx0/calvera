package com.winnerx0.calvera.analyzer.internal;

import com.winnerx0.calvera.auth.TokenService;
import com.winnerx0.calvera.github.GithubConnectionService;
import com.winnerx0.calvera.reviews.PrReviewService;
import com.winnerx0.calvera.reviews.PrReviewView;
import com.winnerx0.calvera.reviews.PublicationStatus;
import com.winnerx0.calvera.reviews.ReviewStatus;
import com.winnerx0.calvera.reviews.ReviewWork;
import com.winnerx0.calvera.users.UserService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.startsWith;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = "calvera.review.worker.enabled=false")
@AutoConfigureMockMvc
class ReviewFlowTests {

    private static final String REPO = "owner/repo";
    private static final String HEAD = "a".repeat(40);
    private static final String BASE = "b".repeat(40);
    private static final String TOKEN = "local-test-github-token";
    private static final int PULL_NUMBER = 12;

    @Autowired MockMvc mvc;
    @Autowired JdbcClient database;
    @Autowired PrReviewService reviews;
    @Autowired TokenService tokens;
    @Autowired UserService users;
    @Autowired AnalysisPipeline pipeline;

    @MockitoBean GithubConnectionService github;
    @MockitoBean GitHubPullRequestClient pullRequests;
    @MockitoBean OpenAiClient ai;

    private final List<Long> fixtureUsers = new ArrayList<>();

    @AfterEach
    void deleteFixtures() {
        fixtureUsers.forEach(id -> database.sql("DELETE FROM users WHERE id = :id").param("id", id).update());
    }

    @Test
    void reviewListAndIndividualReadsArePrivate() throws Exception {
        long owner = user("review-owner");
        long other = user("other-user");
        PrReviewView first = review(owner);
        PrReviewView second = review(other);
        String ownerJwt = bearer(owner);

        mvc.perform(get("/api/reviews")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/reviews/{id}", first.id())).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/projects")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/reviews").header("Authorization", ownerJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].id").value(first.id().intValue()));
        mvc.perform(get("/api/reviews/{id}", second.id()).header("Authorization", ownerJwt))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/reviews/{id}/messages", second.id()).header("Authorization", ownerJwt))
                .andExpect(status().isNotFound());
    }

    @Test
    void oauthStartsWithStandardGithubRoute() throws Exception {
        mvc.perform(get("/oauth2/authorization/github"))
                .andExpect(status().is3xxRedirection())
                .andExpect(header().string("Location", startsWith("https://github.com/login/oauth/authorize?")))
                .andExpect(header().string("Location", containsString("/login/oauth2/code/github")));
    }

    @Test
    void protectsLegacyProjectsAndUsesGithubIdAfterProfileRename() {
        long legacy = user("original-login");
        database.sql("UPDATE users SET legacy_username = 'original-login' WHERE id = :id").param("id", legacy).update();
        PrReviewView saved = review(legacy);
        when(github.findUsersWithAccessToken(anyString())).thenReturn(List.of());
        when(github.findAccessToken(legacy)).thenReturn(Optional.of("old-connection"));
        when(github.identifyGithubAccount("old-connection")).thenReturn(Optional.of(321L));

        long other = users.findOrCreateGithubUser(999L, "original-login", null, null, "different-account");
        fixtureUsers.add(other);
        assertThat(other).isNotEqualTo(legacy);
        assertThat(reviews.findByIdAndOwner(saved.id(), other)).isEmpty();

        long linked = users.findOrCreateGithubUser(321L, "original-login", null, null, TOKEN);
        assertThat(linked).isEqualTo(legacy);
        users.updateUsername(linked, "updated display name").orElseThrow();
        assertThat(users.findOrCreateGithubUser(321L, "new-github-login", null, null, TOKEN)).isEqualTo(legacy);
        assertThat(users.findById(legacy).orElseThrow().username()).isEqualTo("updated display name");
        assertThat(reviews.findByIdAndOwner(saved.id(), linked)).isPresent();
    }

    @Test
    void expiredAnalysisClaimIsReclaimedButAnInterruptedPublishIsNotRetried() {
        long owner = user("reclaim-owner");
        PrReviewView saved = review(owner);
        ReviewWork original = reviews.claimNext().orElseThrow();
        assertThat(original.review().id()).isEqualTo(saved.id());
        assertThat(reviews.claimNext()).isEmpty();

        expireLease(saved.id());
        ReviewWork restarted = reviews.claimNext().orElseThrow();
        assertThat(restarted.review().id()).isEqualTo(saved.id());
        assertThat(restarted.claimToken()).isNotEqualTo(original.claimToken());
        assertThat(reviews.renewClaim(original)).isFalse();
        assertThat(reviews.saveAnalysis(original, "obsolete", List.of(), List.of())).isFalse();
        assertThat(reviews.saveAnalysis(restarted, "completed", List.of(), List.of())).isTrue();
        assertThat(reviews.beginPublication(restarted)).isTrue();

        expireLease(saved.id());
        assertThat(reviews.claimNext()).isEmpty();
        PrReviewView restored = reviews.findByIdAndOwner(saved.id(), owner).orElseThrow();
        assertThat(restored.status()).isEqualTo(ReviewStatus.DONE);
        assertThat(restored.publicationStatus()).isEqualTo(PublicationStatus.UNKNOWN);
        assertThat(restored.summary()).isEqualTo("completed");
        assertThat(restored.githubReviewId()).isNull();
        assertThat(reviews.claimNext()).isEmpty();
    }

    @Test
    void pipelineStoresAnalysisAndDoesNotPostItWhenHeadChanges() {
        long owner = user("revision-owner");
        PrReviewView saved = review(owner);
        when(github.findAccessToken(owner)).thenReturn(Optional.of(TOKEN));
        when(pullRequests.fetchRevision(REPO, PULL_NUMBER, TOKEN))
                .thenReturn(new GitHubPullRequestClient.PrRevision(HEAD, BASE),
                        new GitHubPullRequestClient.PrRevision(HEAD, BASE),
                        new GitHubPullRequestClient.PrRevision("c".repeat(40), BASE));
        when(pullRequests.fetchDiff(REPO, PULL_NUMBER, TOKEN))
                .thenReturn(new GitHubPullRequestClient.PrDiff("test diff", false));
        when(ai.detectBugs("test PR", "test diff")).thenReturn(new OpenAiClient.BugReport("test summary", List.of()));
        float[] vector = new float[1536];
        vector[0] = 1;
        when(ai.embedDiff("test diff")).thenReturn(List.of(new OpenAiClient.Embedding("test diff", vector)));

        pipeline.run(reviews.claimNext().orElseThrow());

        PrReviewView stored = reviews.findByIdAndOwner(saved.id(), owner).orElseThrow();
        assertThat(stored.status()).isEqualTo(ReviewStatus.DONE);
        assertThat(stored.summary()).isEqualTo("test summary");
        assertThat(stored.publicationStatus()).isEqualTo(PublicationStatus.FAILED);
        assertThat(stored.publicationError()).contains("pull request changed");
        assertThat(database.sql("SELECT count(*) FROM embeddings WHERE pr_review_id = :id")
                .param("id", saved.id()).query(Long.class).single()).isEqualTo(1L);
        verify(pullRequests).fetchDiff(REPO, PULL_NUMBER, TOKEN);
        verify(pullRequests, org.mockito.Mockito.times(3)).fetchRevision(REPO, PULL_NUMBER, TOKEN);
        verifyNoMoreInteractions(pullRequests);
    }

    @Test
    void streamingPersistsAnswerBeforeSignalingDone() throws Exception {
        long owner = user("chat-owner");
        PrReviewView saved = review(owner);
        ReviewWork work = reviews.claimNext().orElseThrow();
        reviews.saveAnalysis(work, "Stored review summary", List.of(), List.of());
        reviews.beginPublication(work);
        reviews.finishPublication(work, PublicationStatus.PUBLISHED, 99L, null);
        when(ai.streamAnswer(anyString(), contains("Stored review summary"))).thenReturn(Flux.just("Test ", "answer"));
        String ownerJwt = bearer(owner);

        MvcResult stream = mvc.perform(get("/api/reviews/{id}/chat/stream", saved.id())
                        .param("question", "What changed?").header("Authorization", ownerJwt))
                .andExpect(request().asyncStarted()).andReturn();
        mvc.perform(asyncDispatch(stream)).andExpect(status().isOk())
                .andExpect(content().string(containsString("event:done")));
        mvc.perform(get("/api/reviews/{id}/messages", saved.id()).header("Authorization", ownerJwt))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].content").value("What changed?"))
                .andExpect(jsonPath("$.data[1].content").value("Test answer"));
    }

    private long user(String name) {
        long id = database.sql("INSERT INTO users (name, email, role, joined_at) VALUES (:name, :email, 'USER', NOW()) RETURNING id")
                .param("name", name).param("email", name + "@example.invalid").query(Long.class).single();
        fixtureUsers.add(id);
        return id;
    }

    private PrReviewView review(long owner) {
        long project = database.sql("""
                INSERT INTO projects (name, repository_name, repository_id, user_id, created_at, updated_at)
                VALUES ('test project', :repo, 1, :owner, NOW(), NOW()) RETURNING id
                """).param("repo", REPO).param("owner", owner).query(Long.class).single();
        return reviews.save(UUID.randomUUID().toString(), REPO, PULL_NUMBER, "test PR", "manual", HEAD, BASE, null, project);
    }

    private String bearer(long owner) {
        return "Bearer " + tokens.createTokenPair(owner).accessToken();
    }

    private void expireLease(long review) {
        database.sql("UPDATE pr_reviews SET lease_until = NOW() - INTERVAL '1 second' WHERE id = :id")
                .param("id", review).update();
    }
}
