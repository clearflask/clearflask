package com.smotana.clearflask.store.impl;

import com.google.common.base.Strings;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.common.cache.CacheLoader;
import com.google.common.cache.LoadingCache;
import com.google.common.collect.ConcurrentHashMultiset;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.Iterables;
import com.google.common.collect.Lists;
import com.google.common.collect.Multiset;
import com.google.common.util.concurrent.ThreadFactoryBuilder;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.Module;
import com.google.inject.Singleton;
import com.kik.config.ice.ConfigSystem;
import com.kik.config.ice.annotations.DefaultValue;
import com.smotana.clearflask.api.model.ConvoMessage;
import com.smotana.clearflask.api.model.CreateMessageResponse;
import com.smotana.clearflask.core.ServiceInjector.Environment;
import com.smotana.clearflask.store.*;
import com.smotana.clearflask.store.LlmHistoryStore.MessageModel;
import com.smotana.clearflask.util.LogUtil;
import com.smotana.clearflask.web.ApiException;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.*;
import dev.langchain4j.model.StreamingResponseHandler;
import dev.langchain4j.model.openai.OpenAiChatModelName;
import dev.langchain4j.model.openai.OpenAiStreamingChatModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.service.tool.ToolExecution;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import rx.Observable;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;
import java.util.stream.Stream;

@Slf4j
@Singleton
public class LangChainLlmAgentStore implements LlmAgentStore {

    public interface Config {

        @DefaultValue("GPT_4_O_MINI")
        OpenAiChatModelName openAiModelName();

        Observable<OpenAiChatModelName> openAiModelNameObservable();

        @DefaultValue("none")
        String openAiApiKey();

        Observable<String> openAiApiKeyObservable();

        @DefaultValue("https://api.openai.com/v1")
        String openAiBaseUrl();

        Observable<String> openAiBaseUrlObservable();

        @DefaultValue("0.7")
        Double temperature();

        Observable<Double> temperatureObservable();

        /** Logs all questions, answers and the posts they are based on. */
        @DefaultValue("false")
        Boolean debugLogging();

        Observable<Boolean> debugLoggingObservable();

        @DefaultValue("PT1M")
        Duration timeout();

        Observable<Duration> timeoutObservable();

        /**
         * Upper bound for producing an answer including tool calls; streams still waiting are closed. Extended if
         * needed to fit the model timeout of each generation.
         */
        @DefaultValue("PT5M")
        Duration answerTimeout();

        @DefaultValue("10")
        int maxStreamsPerAccount();

        /**
         * Questions of one project owner being answered at the same time, zero or less for no limit. The model client only
         * runs five requests at a time for everyone. Does not apply to self-hosted installs.
         */
        @DefaultValue("3")
        int maxPendingAnswersPerOwner();

        /** Upper bound for the length of each response of the model, zero or less for no limit. */
        @DefaultValue("4000")
        int maxResponseTokens();

        Observable<Integer> maxResponseTokensObservable();

        /** How many times tools can be used for an answer. The model then has to answer with what it has. */
        @DefaultValue("5")
        int maxToolRounds();

        @DefaultValue("3")
        int maxToolCallsPerRound();

        /** Results of tools exceeding this in total are left out, all of them have to fit into the context of the model. */
        @DefaultValue("60000")
        int maxToolTokensPerAnswer();

        /**
         * Tokens usable per day by all projects of one project owner, zero or less for no limit. Counted in memory.
         * Does not apply to self-hosted installs.
         */
        @DefaultValue("5000000")
        long maxTokensPerDayPerOwner();
    }

    @Inject
    private Config config;
    @Inject
    private LlmPromptStore llmPromptStore;
    @Inject
    private LlmMemoryStore llmMemoryStore;
    @Inject
    private LlmHistoryStore llmHistoryStore;
    @Inject
    private LlmToolingStore llmToolingStore;
    @Inject
    private ProjectStore projectStore;
    @Inject
    private Environment env;

    /** Answers being generated by this instance, by project, convo and message id. */
    private final ConcurrentMap<List<String>, PendingAnswer> pendingAnswers = new ConcurrentHashMap<>();
    /** Number of open streams by account id. */
    private final Multiset<String> openStreams = ConcurrentHashMultiset.create();
    /** Tokens used within a day starting with the first use, by project owner account id. */
    private final LoadingCache<String, AtomicLong> tokensUsedByOwner = CacheBuilder.newBuilder()
            .expireAfterWrite(Duration.ofDays(1))
            .build(CacheLoader.from(ownerAccountId -> new AtomicLong()));
    /** Project owner account id by answer being generated. Expires in case the model never reports back. */
    private final Cache<Object, String> generatingByOwner = CacheBuilder.newBuilder()
            .expireAfterWrite(Duration.ofMinutes(30))
            .build();
    private final ScheduledThreadPoolExecutor answerTimeoutExecutor = new ScheduledThreadPoolExecutor(1, new ThreadFactoryBuilder()
            .setDaemon(true).setNameFormat("LangChainLlmAgentStore-answer-timeout-%d").build());
    private volatile OpenAiStreamingChatModel model;

    @Inject
    public void setup() {
        // An idle thread would keep this version of the application in memory after it is undeployed
        answerTimeoutExecutor.setKeepAliveTime(10, TimeUnit.SECONDS);
        answerTimeoutExecutor.allowCoreThreadTimeOut(true);

        Stream.of(
                        config.openAiModelNameObservable(),
                        config.openAiApiKeyObservable(),
                        config.openAiBaseUrlObservable(),
                        config.temperatureObservable(),
                        config.debugLoggingObservable(),
                        config.timeoutObservable(),
                        config.maxResponseTokensObservable()
                )
                .forEach(o -> o.subscribe(v -> setupModel()));
        setupModel();
    }

    private void setupModel() {
        this.model = OpenAiStreamingChatModel.builder()
                .apiKey(config.openAiApiKey())
                .baseUrl(config.openAiBaseUrl())
                .modelName(config.openAiModelName())
                .logRequests(config.debugLogging())
                .logResponses(config.debugLogging())
                .temperature(config.temperature())
                .timeout(config.timeout())
                .maxTokens(config.maxResponseTokens() > 0 ? config.maxResponseTokens() : null)
                // Parallel tool calls are on by default, setting it is refused for requests without tools
                .build();
    }

    @Override
    public void checkCanAsk(String projectId) {
        if (Strings.isNullOrEmpty(config.openAiApiKey()) || "none".equals(config.openAiApiKey())) {
            throw new ApiException(javax.ws.rs.core.Response.Status.PAYMENT_REQUIRED, "AI not enabled");
        }

        long maxTokens = config.maxTokensPerDayPerOwner();
        if (maxTokens > 0
                && !env.isSelfHostLike()
                && getTokensUsed(projectId).map(AtomicLong::get).orElse(0L) >= maxTokens) {
            throw new ApiException(javax.ws.rs.core.Response.Status.TOO_MANY_REQUESTS, "Daily AI usage limit reached, please try again tomorrow");
        }

        getOwnerAccountId(projectId).ifPresent(this::checkPendingAnswers);
    }

    @Override
    public CreateMessageResponse ask(String projectId, String accountId, String convoId, String question, Optional<String> promptOverrideOpt) {

        checkCanAsk(projectId);

        Object generation = new Object();
        getOwnerAccountId(projectId).ifPresent(ownerAccountId -> {
            synchronized (generatingByOwner) {
                checkPendingAnswers(ownerAccountId);
                generatingByOwner.put(generation, ownerAccountId);
            }
        });
        try {
            return ask(projectId, accountId, convoId, question, promptOverrideOpt, () -> generatingByOwner.invalidate(generation));
        } catch (RuntimeException ex) {
            generatingByOwner.invalidate(generation);
            throw ex;
        }
    }

    private void checkPendingAnswers(String ownerAccountId) {
        int maxPendingAnswers = config.maxPendingAnswersPerOwner();
        if (maxPendingAnswers > 0
                && !env.isSelfHostLike()
                && generatingByOwner.asMap().values().stream().filter(ownerAccountId::equals).count() >= maxPendingAnswers) {
            throw new ApiException(javax.ws.rs.core.Response.Status.TOO_MANY_REQUESTS, "Too many questions asked at the same time, please wait for an answer");
        }
    }

    /**
     * @param onGenerated Called once the model is no longer used for this answer
     */
    private CreateMessageResponse ask(String projectId, String accountId, String convoId, String question, Optional<String> promptOverrideOpt, Runnable onGenerated) {

        UserMessage newMessage = UserMessage.from(question);
        MessageModel questionMessageModel = llmHistoryStore.putMessage(llmHistoryStore.genMessageId(), convoId, ConvoMessage.AuthorTypeEnum.USER, question);
        llmMemoryStore.add(convoId, newMessage);

        SystemMessage prompt = promptOverrideOpt
                .map(SystemMessage::from)
                .orElseGet(() -> llmPromptStore.getPrompt(projectId, accountId));
        List<ChatMessage> memoryMessages = llmMemoryStore.messages(convoId);
        List<ChatMessage> messages = Lists.newArrayList();
        messages.add(prompt);
        messages.addAll(memoryMessages);
        // Memory drops messages that exceed its capacity, which may include this one
        if (memoryMessages.isEmpty() || !newMessage.equals(Iterables.getLast(memoryMessages))) {
            messages.add(newMessage);
        }

        String responseMessageId = llmHistoryStore.genMessageId();

        AtomicInteger toolRounds = new AtomicInteger();
        AtomicLong toolTokens = new AtomicLong();

        log.info("User message request, project {} account {} convo {} length {}",
                projectId, accountId, convoId, question.length());

        PendingAnswer pendingAnswer = new PendingAnswer(ImmutableList.of(projectId, convoId, responseMessageId), onGenerated);
        pendingAnswers.put(pendingAnswer.getKey(), pendingAnswer);

        StreamingResponseHandler<AiMessage> handler = new StreamingResponseHandler<>() {
            @Override
            public void onNext(String token) {
                pendingAnswer.onNext(token);
            }

            @Override
            public void onError(Throwable th) {
                if (LogUtil.rateLimitAllowLog("LangChainLlmAgentStore-onError")) {
                    log.warn("Failed to produce llm message", th);
                }
                fail("Failed to ask AI, please try again later.");
            }

            @Override
            public void onComplete(Response<AiMessage> response) {
                try {
                    log.info("LLM message completed {} tokens: {} [{} IN] [{} OUT]",
                            response.finishReason(),
                            response.tokenUsage().totalTokenCount(),
                            response.tokenUsage().inputTokenCount(),
                            response.tokenUsage().outputTokenCount());
                    recordTokensUsed(projectId, response.tokenUsage());

                    // The convo may have been deleted in the meantime, do not write any of it back
                    if (llmHistoryStore.getConvo(projectId, accountId, convoId).isEmpty()) {
                        log.info("Convo deleted while producing llm message, project {} convo {}", projectId, convoId);
                        pendingAnswer.finish();
                        return;
                    }

                    // Handle tool execution requests
                    if (response.content().hasToolExecutionRequests()) {

                        // Recursion safeguard
                        if (toolRounds.incrementAndGet() > config.maxToolRounds()) {
                            if (LogUtil.rateLimitAllowLog("LangChainLlmAgentStore-recursion-limit")) {
                                log.error("Recursion limit reached, stopping execution");
                            }
                            fail("AI fell into recursion, please try again later.");
                            return;
                        }

                        // Fetch data
                        List<ToolExecutionRequest> toolRequests = response.content().toolExecutionRequests();
                        int maxToolCalls = config.maxToolCallsPerRound();
                        ImmutableList<ToolExecutionResultMessage> toolResponseMessages = IntStream.range(0, toolRequests.size())
                                .parallel()
                                .mapToObj(i -> i < maxToolCalls
                                        ? runTool(projectId, toolRequests.get(i))
                                        // The model requires a result for each of its requests
                                        : ToolExecutionResultMessage.from(toolRequests.get(i), "Not executed, only the first " + maxToolCalls
                                        + " tool calls at a time are. Repeat this call if you still need its result."))
                                .collect(ImmutableList.toImmutableList())
                                .stream()
                                .map(result -> toolTokens.addAndGet(LangChainLlmToolingStore.TOKENIZER.estimateTokenCountInText(result.text())) <= config.maxToolTokensPerAnswer()
                                        ? result
                                        : new ToolExecutionResultMessage(result.id(), result.toolName(), "Left out, too much data was requested in total. Answer with what you have."))
                                .collect(ImmutableList.toImmutableList());
                        messages.add(response.content());
                        messages.addAll(toolResponseMessages);

                        // Re-run the model with the results
                        LangChainLlmAgentStore.this.model.generate(messages, getTools(toolRounds.get()), this);
                        llmMemoryStore.addAll(convoId, ImmutableList.<ChatMessage>builder()
                                .add(response.content())
                                .addAll(toolResponseMessages)
                                .build());
                        return;
                    }

                    // Send the final message
                    MessageModel messageModel = llmHistoryStore.putMessage(responseMessageId, convoId, ConvoMessage.AuthorTypeEnum.AI, response.content().text(),
                            Optional.ofNullable(response.tokenUsage().inputTokenCount()).map(Long::valueOf).orElse(null),
                            Optional.ofNullable(response.tokenUsage().outputTokenCount()).map(Long::valueOf).orElse(null));
                    pendingAnswer.complete(messageModel);
                    llmMemoryStore.add(convoId, response.content());
                } catch (Exception ex) {
                    if (LogUtil.rateLimitAllowLog("LangChainLlmAgentStore-onError-fail")) {
                        log.warn("Error handling completed message write", ex);
                    }
                    fail("Failed to ask AI, please try again later.");
                }
            }

            private void fail(String message) {
                if (pendingAnswer.isStored()) {
                    return;
                }
                try {
                    if (llmHistoryStore.getConvo(projectId, accountId, convoId).isPresent()) {
                        pendingAnswer.complete(llmHistoryStore.putMessage(responseMessageId, convoId, ConvoMessage.AuthorTypeEnum.ALERT, message));
                    }
                } catch (Exception ex) {
                    if (LogUtil.rateLimitAllowLog("LangChainLlmAgentStore-onError-fail")) {
                        log.warn("Error handling error message write", ex);
                    }
                } finally {
                    pendingAnswer.finish();
                }
            }
        };
        try {
            answerTimeoutExecutor.schedule(pendingAnswer::close, getAnswerTimeout().toMillis(), TimeUnit.MILLISECONDS);
            this.model.generate(messages, getTools(0), handler);
        } catch (Exception ex) {
            pendingAnswer.close();
            throw ex;
        }

        return new CreateMessageResponse(
                convoId,
                questionMessageModel.toConvoMessage(),
                responseMessageId);
    }

    private ImmutableList<ToolSpecification> getTools(int toolRounds) {
        return toolRounds < config.maxToolRounds() ? llmToolingStore.getTools() : ImmutableList.of();
    }

    private Duration getAnswerTimeout() {
        // The first generation, one after each round of tools, and as much time as one more for the tools themselves
        Duration generationsTimeout = config.timeout().multipliedBy(config.maxToolRounds() + 2L);
        return generationsTimeout.compareTo(config.answerTimeout()) > 0 ? generationsTimeout : config.answerTimeout();
    }

    private ToolExecutionResultMessage runTool(String projectId, ToolExecutionRequest toolExecutionRequest) {
        ToolExecution toolExecution = llmToolingStore.runTool(projectId, toolExecutionRequest);
        return ToolExecutionResultMessage.from(toolExecution.request(), toolExecution.result());
    }

    private Optional<String> getOwnerAccountId(String projectId) {
        return projectStore.getProject(projectId, true)
                .map(ProjectStore.Project::getAccountId);
    }

    private Optional<AtomicLong> getTokensUsed(String projectId) {
        return getOwnerAccountId(projectId)
                .map(tokensUsedByOwner::getUnchecked);
    }

    private void recordTokensUsed(String projectId, TokenUsage tokenUsage) {
        if (tokenUsage.totalTokenCount() != null) {
            getTokensUsed(projectId).ifPresent(tokensUsed -> tokensUsed.addAndGet(tokenUsage.totalTokenCount()));
        }
    }

    @Override
    public Optional<String> getPendingMessageId(String projectId, String convoId) {
        return pendingAnswers.keySet().stream()
                .filter(key -> projectId.equals(key.get(0)) && convoId.equals(key.get(1)))
                .map(key -> key.get(2))
                .findAny();
    }

    @Override
    public void awaitAnswer(String projectId, String accountId, String convoId, String messageId, AnswerSubscriber subscriber) {

        // If the message is still in progress, the asynchronous process will stream tokens and then call onComplete
        // when the message is complete.
        // A known message ID must not let a subscriber in another conversation intercept live tokens.
        PendingAnswer pendingAnswer = pendingAnswers.get(ImmutableList.of(projectId, convoId, messageId));
        if (pendingAnswer != null && pendingAnswer.subscribe(accountId, subscriber)) {
            return;
        }

        // Otherwise it is already stored since an answer is only marked as done afterwards.
        MessageModel messageModel = this.llmHistoryStore.getMessage(convoId, messageId)
                .orElseThrow(() -> new ApiException(javax.ws.rs.core.Response.Status.NOT_FOUND, "Message not found"));
        try {
            subscriber.onComplete(messageModel);
        } finally {
            subscriber.onClose();
        }
    }

    /**
     * Answer being generated along with everyone waiting for it. Every accepted subscriber is closed exactly once.
     */
    @RequiredArgsConstructor
    private class PendingAnswer {
        @Getter
        private final List<String> key;
        private final Runnable onGenerated;
        private final StringBuilder tokens = new StringBuilder();
        /** Account id by subscriber. Whoever removes the entry is responsible for closing the subscriber. */
        private final ConcurrentMap<AnswerSubscriber, String> subscribers = new ConcurrentHashMap<>();
        private volatile boolean done = false;
        /** Unlike done, not set when closed on timeout while the answer is still being generated. */
        @Getter
        private volatile boolean stored = false;

        /**
         * @return False if the answer is no longer pending
         */
        synchronized boolean subscribe(String accountId, AnswerSubscriber subscriber) {
            if (done) {
                return false;
            }
            if (openStreams.add(accountId, 1) >= config.maxStreamsPerAccount()) {
                openStreams.remove(accountId);
                throw new ApiException(javax.ws.rs.core.Response.Status.TOO_MANY_REQUESTS, "Too many answers open at the same time");
            }
            subscribers.put(subscriber, accountId);
            if (done) {
                // Closed on timeout just now, which does not wait for the lock
                closeSubscriber(subscriber);
            } else if (tokens.length() > 0) {
                send(subscriber, () -> subscriber.onNext(tokens.toString()));
            }
            return true;
        }

        synchronized void onNext(String token) {
            tokens.append(token);
            subscribers.keySet().forEach(subscriber -> send(subscriber, () -> subscriber.onNext(token)));
        }

        /** Message must already be stored. */
        void complete(MessageModel messageModel) {
            stored = true;
            synchronized (this) {
                done = true;
                subscribers.keySet().forEach(subscriber -> send(subscriber, () -> subscriber.onComplete(messageModel)));
            }
            finish();
        }

        /** Unlike closing on timeout, nothing is being generated anymore. */
        void finish() {
            onGenerated.run();
            close();
        }

        /** Must not wait for the lock, it may be held by a write to an unresponsive subscriber. */
        void close() {
            done = true;
            pendingAnswers.remove(key, this);
            subscribers.keySet().forEach(this::closeSubscriber);
        }

        private void send(AnswerSubscriber subscriber, Runnable sender) {
            try {
                sender.run();
            } catch (Exception ex) {
                if (LogUtil.rateLimitAllowLog("LangChainLlmAgentStore-send-fail")) {
                    log.warn("Failed to write to subscriber", ex);
                }
                closeSubscriber(subscriber);
            }
        }

        private void closeSubscriber(AnswerSubscriber subscriber) {
            String accountId = subscribers.remove(subscriber);
            if (accountId == null) {
                return;
            }
            openStreams.remove(accountId);
            try {
                subscriber.onClose();
            } catch (Exception ex) {
                if (LogUtil.rateLimitAllowLog("LangChainLlmAgentStore-close-fail")) {
                    log.warn("Failed to close subscriber", ex);
                }
            }
        }
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(LlmAgentStore.class).to(LangChainLlmAgentStore.class).asEagerSingleton();
                install(ConfigSystem.configModule(LangChainLlmAgentStore.Config.class));
            }
        };
    }
}
