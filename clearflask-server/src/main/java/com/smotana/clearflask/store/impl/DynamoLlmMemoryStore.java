package com.smotana.clearflask.store.impl;

import com.google.common.cache.CacheBuilder;
import com.google.common.cache.CacheLoader;
import com.google.common.cache.LoadingCache;
import com.google.common.collect.ImmutableList;
import com.google.gson.Gson;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.Module;
import com.google.inject.Singleton;
import com.kik.config.ice.ConfigSystem;
import com.kik.config.ice.annotations.DefaultValue;
import com.smotana.clearflask.store.LlmMemoryStore;
import com.smotana.clearflask.util.Extern;
import dev.langchain4j.data.message.*;
import dev.langchain4j.model.Tokenizer;
import dev.langchain4j.model.openai.OpenAiTokenizer;
import io.dataspray.singletable.SingleTable;
import io.dataspray.singletable.TableSchema;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.NotNull;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Slf4j
@Singleton
public class DynamoLlmMemoryStore implements LlmMemoryStore {

    public interface Config {
        @DefaultValue("10000")
        Integer memoryMaxTokens();
    }

    @Inject
    private Config config;
    @Inject
    private LangChainLlmAgentStore.Config configAgentStore;
    @Inject
    private SingleTable singleTable;
    @Inject
    private Gson gson;

    private TableSchema<MessagesModel> messagesSchema;
    private volatile Tokenizer tokenizer;

    @Inject
    private void setup() {
        messagesSchema = singleTable.parseTableSchema(MessagesModel.class);

        setupTokenizer();
        configAgentStore.openAiModelNameObservable().subscribe(v -> setupTokenizer());
    }

    private void setupTokenizer() {
        tokenizer = new OpenAiTokenizer(configAgentStore.openAiModelName());
    }

    LoadingCache<String, MessagesModel> messagesModelCache = CacheBuilder.newBuilder()
            .expireAfterAccess(Duration.ofMinutes(10L))
            .build(new CacheLoader<>() {
                @Override
                public MessagesModel load(@NotNull String convoId) throws Exception {
                    return fetchMessagesModel(convoId);
                }
            });

    @Extern
    public String messagesExtern(String convoId) {
        return gson.toJson(messages(convoId));
    }

    @Override
    public List<ChatMessage> messages(String convoId) {
        return messagesModelCache.getUnchecked(convoId).getMessages();
    }

    @Override
    public void add(String convoId, ChatMessage message) {
        addAll(convoId, ImmutableList.of(message));
    }

    @Override
    public void addAll(String convoId, List<ChatMessage> newMessages) {
        MessagesModel messagesModel = messagesModelCache.getUnchecked(convoId);
        ImmutableList<ChatMessage> messages = messagesModel.getMessages();
        messages = ImmutableList.<ChatMessage>builderWithExpectedSize(messages.size() + 1)
                .addAll(messages)
                .addAll(newMessages)
                .build();
        messages = ensureCapacity(
                messages,
                config.memoryMaxTokens(),
                tokenizer);
        messagesModel = messagesModel.toBuilder()
                .messagesJson(messages.stream()
                        .map(ChatMessageSerializer::messageToJson)
                        .collect(ImmutableList.toImmutableList()))
                .build();
        messagesSchema.table().putItem(messagesSchema.toItem(messagesModel));
        this.messagesModelCache.put(convoId, messagesModel);
    }

    @Override
    public void delete(String convoId) {
        messagesSchema.table().deleteItem(messagesSchema.primaryKey(Map.of(
                "convoId", convoId)));
        this.messagesModelCache.invalidate(convoId);
    }

    private MessagesModel fetchMessagesModel(String convoId) {
        return Optional.ofNullable(messagesSchema.fromItem(messagesSchema.table().getItem(messagesSchema.primaryKey(Map.of(
                        "convoId", convoId)))))
                .orElseGet(() -> new MessagesModel(convoId, ImmutableList.of()));
    }

    /**
     * Trims down messages to fit in memory.
     * <p/>
     * <ul>
     *     <li>Evicts tool requests along with their results first, answers already include what was learned from them</li>
     *     <li>Ensures total count of tokens fits into maxTokens </li>
     *     <li>Removes orphaned {@link ToolExecutionResultMessage} messages</li>
     *     <li>Ensures only last {@link SystemMessage} is retained</li>
     * </ul>
     * Based on {@link dev.langchain4j.memory.chat.TokenWindowChatMemory#ensureCapacity}.
     */
    private ImmutableList<ChatMessage> ensureCapacity(ImmutableList<ChatMessage> messages, int maxTokens, Tokenizer tokenizer) {

        messages = evictToolMessages(messages, maxTokens, tokenizer);

        ImmutableList.Builder<ChatMessage> trimmedMessagesBuilder = ImmutableList.builder();
        boolean evictOrphanedToolExecutionResultMessages = false;
        long currentTokenCount = messages.stream().mapToLong(message -> estimateTokenCount(message, tokenizer)).sum();
        log.trace("Ensuring capacity for {} messages up to {} tokens, currently at {}", messages.size(), maxTokens, currentTokenCount);

        // Find and remove system messages first, retaining only the most recent one
        long removeSystemMessageCount = 0;
        boolean seenSystemMessage = false;
        // Iterate through messages from most recent to oldest
        for (ChatMessage message : messages.reverse()) {
            if (message instanceof SystemMessage) {
                if (!seenSystemMessage) {
                    // Retain the latest system message
                    seenSystemMessage = true;
                } else {
                    // Evict all other system messages
                    // Remove tokens for these messages now so we have a chance to keep other messages later
                    currentTokenCount -= estimateTokenCount(message, tokenizer);
                    removeSystemMessageCount++;
                }
            }
        }

        for (ChatMessage message : messages) {

            // Evict tool result messages if requested
            if (evictOrphanedToolExecutionResultMessages) {
                if (message instanceof ToolExecutionResultMessage) {
                    currentTokenCount -= estimateTokenCount(message, tokenizer);
                    log.trace("Evicting tool result message: {}", message.text());
                    continue; // Message evicted
                } else {
                    evictOrphanedToolExecutionResultMessages = false;
                }
            }

            // Keep all but one system message
            if (message instanceof SystemMessage) {
                if (removeSystemMessageCount > 0) {
                    // Don't count tokens here, already subtracted above
                    log.trace("Evicting system message: {}", message.text());
                    removeSystemMessageCount--;
                    continue; // Message evicted
                } else {
                    trimmedMessagesBuilder.add(message);
                    continue; // Message retained
                }
            }

            // Retain message if it fits
            if (currentTokenCount <= maxTokens) {
                trimmedMessagesBuilder.add(message);
                continue; // Message retained
            }

            // Message evicted
            log.trace("Evicting message that doesn't fit: {}", message.text());
            currentTokenCount -= estimateTokenCount(message, tokenizer);
            // Some LLMs (e.g. OpenAI) prohibit ToolExecutionResultMessage(s) without corresponding AiMessage,
            // so we have to automatically evict orphan ToolExecutionResultMessage(s) if AiMessage was evicted
            if (message instanceof AiMessage && ((AiMessage) message).hasToolExecutionRequests()) {
                evictOrphanedToolExecutionResultMessages = true;
            }
        }

        return trimmedMessagesBuilder.build();
    }

    private ImmutableList<ChatMessage> evictToolMessages(ImmutableList<ChatMessage> messages, int maxTokens, Tokenizer tokenizer) {
        long currentTokenCount = messages.stream().mapToLong(message -> estimateTokenCount(message, tokenizer)).sum();
        ImmutableList.Builder<ChatMessage> messagesBuilder = ImmutableList.builder();
        boolean isEvicting = false;
        for (ChatMessage message : messages) {
            // Results follow their request and share its fate
            if (!(message instanceof ToolExecutionResultMessage)) {
                isEvicting = currentTokenCount > maxTokens
                        && message instanceof AiMessage
                        && ((AiMessage) message).hasToolExecutionRequests();
            }
            if (isEvicting) {
                currentTokenCount -= estimateTokenCount(message, tokenizer);
            } else {
                messagesBuilder.add(message);
            }
        }
        return messagesBuilder.build();
    }

    private long estimateTokenCount(ChatMessage message, Tokenizer tokenizer) {
        try {
            return tokenizer.estimateTokenCountInMessage(message);
        } catch (RuntimeException ex) {
            // The model may request a tool with arguments that cannot be parsed
            return tokenizer.estimateTokenCountInText(ChatMessageSerializer.messageToJson(message));
        }
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(LlmMemoryStore.class).to(DynamoLlmMemoryStore.class).asEagerSingleton();
                install(ConfigSystem.configModule(Config.class));
            }
        };
    }
}
