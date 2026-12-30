package com.winnerx0.calvera.analyzer.internal;

import com.winnerx0.calvera.reviews.AiAssistant;
import com.winnerx0.calvera.reviews.BugFinding;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.converter.BeanOutputConverter;
import org.springframework.ai.converter.MarkdownCodeBlockCleaner;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

@Component
class OpenAiClient implements AiAssistant {

    private static final Set<String> SEVERITIES = Set.of("high", "medium", "low");
    private static final Set<String> CATEGORIES = Set.of("bug", "security", "logic", "performance");

    private static final String BUG_DETECTION_SYSTEM_PROMPT = """
            You are a senior software engineer doing a careful pull-request review. You will be \
            given the PR title and its unified diff. Identify likely BUGS introduced or left \
            unaddressed by this change — for example: null/undefined dereferences, off-by-one \
            and boundary errors, incorrect conditionals, resource leaks, race conditions, \
            unhandled errors, security issues (injection, missing authz, secret leakage), and \
            broken or missing edge-case handling.

            Rules:
            - Only report genuine, high-confidence problems. Do NOT report style, formatting, \
              naming, or subjective preferences.
            - Reference file paths exactly as they appear in the diff, and use line numbers from \
              the NEW version of the file (the `+` / right side of the diff).
            - For `startLine`/`endLine`, point at the changed line(s) where the bug lives.
            - `severity` must be one of: high, medium, low.
            - `category` must be one of: bug, security, logic, performance.
            - `suggestion` is optional; when you are confident, provide a minimal fix as a fenced \
              unified-diff block, otherwise leave it empty.
            - Write a short `summary` (2-4 sentences) describing the overall risk of the PR. If \
              you find no real issues, return an empty findings list and say so in the summary.
            """;

    private final ChatClient chatClient;
    private final EmbeddingModel embeddingModel;
    private final BeanOutputConverter<BugReport> outputConverter = new BeanOutputConverter<>(BugReport.class);
    private final ObjectReader outputReader;
    private final MarkdownCodeBlockCleaner codeBlockCleaner = new MarkdownCodeBlockCleaner();

    OpenAiClient(ChatClient.Builder builder, EmbeddingModel embeddingModel, JsonMapper jsonMapper) {
        this.chatClient = builder.build();
        this.embeddingModel = embeddingModel;
        this.outputReader = jsonMapper.readerFor(BugReport.class)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    }

    BugReport detectBugs(String prTitle, String diff) {
        String user = "PR title: " + (prTitle == null ? "(none)" : prTitle)
                + "\n\nUnified diff:\n" + diff
                + "\n\n" + outputConverter.getFormat();

        String content = chatClient.prompt()
                .system(BUG_DETECTION_SYSTEM_PROMPT)
                .user(user)
                .call()
                .content();

        if (content == null || content.isBlank()) {
            throw new IllegalStateException(
                    "Model returned an empty response (likely token budget exhausted before output)");
        }

        BugReport report;
        try {
            report = outputReader.readValue(codeBlockCleaner.clean(content.strip()));
        } catch (RuntimeException error) {
            throw new IllegalStateException("The model did not return a valid review report.", error);
        }
        if (report == null || !hasText(report.summary()) || report.findings() == null
                || report.findings().stream().anyMatch(finding -> !validFinding(finding))) {
            throw new IllegalStateException("The model returned an incomplete review report.");
        }
        return report;
    }

    @Override
    public float[] embed(String text) {
        return embeddingModel.embed(text);
    }

    @Override
    public Flux<String> streamAnswer(String systemPrompt, String userPrompt) {
        return chatClient.prompt()
                .system(systemPrompt)
                .user(userPrompt)
                .stream()
                .content();
    }

    @Override
    public String answer(String systemPrompt, String userPrompt) {
        return chatClient.prompt()
                .system(systemPrompt)
                .user(userPrompt)
                .call()
                .content();
    }

    List<Embedding> embedDiff(String diff){

        Document document = new Document(diff);

        TokenTextSplitter textSplitter = TokenTextSplitter.builder()
                .withChunkSize(500)
                .withMinChunkSizeChars(100)
                .withMinChunkLengthToEmbed(10)
                .withMaxNumChunks(5000)
                .withKeepSeparator(true)
                .withPunctuationMarks(List.of('.', '!', '?', ';', '\n'))
                .build();

        List<Document> chunks = textSplitter.apply(List.of(document));

        List<Embedding> embeddings = new ArrayList<>();

        for(var chunk : chunks){
            embeddings.add(new Embedding(chunk.getText(), this.embeddingModel.embed(chunk.getText())));
        }
        return embeddings;

    }

    private boolean validFinding(BugFinding finding) {
        return finding != null && hasText(finding.file()) && hasText(finding.title()) && hasText(finding.description())
                && finding.startLine() > 0 && finding.endLine() >= finding.startLine()
                && finding.severity() != null && SEVERITIES.contains(finding.severity())
                && finding.category() != null && CATEGORIES.contains(finding.category());
    }

    private boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    record BugReport(String summary, List<BugFinding> findings) {
    }

    record Embedding(String text, float[] embeddings){}
}
