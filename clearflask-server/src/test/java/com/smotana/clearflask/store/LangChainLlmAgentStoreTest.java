// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store;

import com.google.common.collect.ImmutableList;
import com.smotana.clearflask.api.model.ConvoMessage.AuthorTypeEnum;
import com.smotana.clearflask.core.ServiceInjector.Environment;
import com.smotana.clearflask.store.LlmAgentStore.AnswerSubscriber;
import com.smotana.clearflask.store.LlmHistoryStore.ConvoModel;
import com.smotana.clearflask.store.LlmHistoryStore.MessageModel;
import com.smotana.clearflask.store.impl.LangChainLlmAgentStore;
import com.smotana.clearflask.web.ApiException;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.StreamingResponseHandler;
import dev.langchain4j.model.openai.OpenAiStreamingChatModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.model.output.TokenUsage;
import dev.langchain4j.service.tool.ToolExecution;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.lang.reflect.Field;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SuppressWarnings("unchecked")
public class LangChainLlmAgentStoreTest {

    private final LangChainLlmAgentStore store = new LangChainLlmAgentStore();
    private final LangChainLlmAgentStore.Config config = mock(LangChainLlmAgentStore.Config.class);
    private final LlmHistoryStore history = mock(LlmHistoryStore.class);
    private final LlmMemoryStore memory = mock(LlmMemoryStore.class);
    private final LlmToolingStore tooling = mock(LlmToolingStore.class);
    private final OpenAiStreamingChatModel model = mock(OpenAiStreamingChatModel.class);

    @Before
    public void setup() throws Exception {
        when(config.openAiApiKey()).thenReturn("test-key");
        when(config.answerTimeout()).thenReturn(Duration.ofMinutes(5));
        when(config.timeout()).thenReturn(Duration.ofMillis(10));
        when(config.maxStreamsPerAccount()).thenReturn(2);
        when(config.maxToolCallsPerRound()).thenReturn(3);
        when(config.maxToolRounds()).thenReturn(1);
        when(config.maxToolTokensPerAnswer()).thenReturn(1000);
        when(config.maxTokensPerDayPerOwner()).thenReturn(100L);

        AtomicInteger nextMessageId = new AtomicInteger();
        when(history.genMessageId()).thenAnswer(i -> "msg" + nextMessageId.getAndIncrement());
        when(history.putMessage(any(), any(), any(), any())).thenAnswer(i -> new MessageModel(
                i.getArgument(1), i.getArgument(0), Instant.now(), i.getArgument(2), i.getArgument(3), null, null));
        when(history.putMessage(any(), any(), any(), any(), any(), any())).thenAnswer(i -> new MessageModel(
                i.getArgument(1), i.getArgument(0), Instant.now(), i.getArgument(2), i.getArgument(3), i.getArgument(4), i.getArgument(5)));
        when(history.getMessage(any(), any())).thenReturn(Optional.empty());
        when(history.getConvo("project", "account", "convo"))
                .thenReturn(Optional.of(new ConvoModel("project", "account", "convo", Instant.now(), "title")));
        LlmPromptStore prompts = mock(LlmPromptStore.class);
        when(prompts.getPrompt("project", "account")).thenReturn(SystemMessage.from("system"));
        when(tooling.getTools()).thenReturn(ImmutableList.of());
        when(tooling.runTool(any(), any())).thenAnswer(i -> ToolExecution.builder()
                .request(i.getArgument(1)).result("result").build());
        ProjectStore projects = mock(ProjectStore.class);
        ProjectStore.Project project = mock(ProjectStore.Project.class);
        when(project.getAccountId()).thenReturn("owner");
        when(projects.getProject("project", true)).thenReturn(Optional.of(project));

        inject("config", config);
        inject("llmHistoryStore", history);
        inject("llmPromptStore", prompts);
        inject("llmMemoryStore", memory);
        inject("llmToolingStore", tooling);
        inject("projectStore", projects);
        inject("env", Environment.PRODUCTION_AWS);
        inject("model", model);
    }

    @Test
    public void unknownMessageIsRejected() {
        AnswerSubscriber subscriber = mock(AnswerSubscriber.class);
        ApiException ex = assertThrows(ApiException.class, () -> store.awaitAnswer("project", "account", "convo", "random", subscriber));
        assertEquals(404, ex.getStatus().getStatusCode());
        verify(subscriber, never()).onComplete(any());
    }

    @Test
    public void storedMessageIsDeliveredAndClosed() {
        MessageModel stored = new MessageModel("convo", "stored", Instant.now(), AuthorTypeEnum.AI, "answer", null, null);
        when(history.getMessage("convo", "stored")).thenReturn(Optional.of(stored));
        AnswerSubscriber subscriber = mock(AnswerSubscriber.class);
        store.awaitAnswer("project", "account", "convo", "stored", subscriber);
        InOrder order = inOrder(subscriber);
        order.verify(subscriber).onComplete(stored);
        order.verify(subscriber).onClose();
    }

    @Test
    public void pendingAnswerStreamsToAllSubscribersThenCloses() {
        String messageId = ask();
        StreamingResponseHandler<AiMessage> handler = handler();
        handler.onNext("a");
        AnswerSubscriber first = mock(AnswerSubscriber.class);
        store.awaitAnswer("project", "account", "convo", messageId, first);
        handler.onNext("b");
        AnswerSubscriber second = mock(AnswerSubscriber.class);
        store.awaitAnswer("project", "account", "convo", messageId, second);
        handler.onNext("c");
        handler.onComplete(response(AiMessage.from("abc"), 1));

        InOrder order = inOrder(first, second);
        order.verify(first).onNext("a");
        order.verify(first).onNext("b");
        order.verify(second).onNext("ab");
        verify(first).onNext("c");
        verify(second).onNext("c");
        for (AnswerSubscriber subscriber : List.of(first, second)) {
            verify(subscriber).onComplete(argThat(message -> "abc".equals(message.getContent())));
            verify(subscriber).onClose();
        }
    }

    @Test
    public void streamsAreClosedWhenAnswerCannotBeStored() {
        String messageId = ask();
        AnswerSubscriber subscriber = subscribe(messageId);
        doThrow(new RuntimeException("expected")).when(history).putMessage(any(), any(), any(), any());
        doThrow(new RuntimeException("expected")).when(history).putMessage(any(), any(), any(), any(), any(), any());
        handler().onComplete(response(AiMessage.from("answer"), 1));
        verify(subscriber).onClose();
    }

    @Test
    public void streamsAreClosedWhenWriteFails() {
        String messageId = ask();
        AnswerSubscriber subscriber = mock(AnswerSubscriber.class);
        doThrow(new RuntimeException("expected")).when(subscriber).onNext(any());
        store.awaitAnswer("project", "account", "convo", messageId, subscriber);
        handler().onNext("a");
        verify(subscriber).onClose();
        handler().onNext("b");
        verify(subscriber, times(1)).onNext(any());
    }

    @Test(timeout = 10_000L)
    public void streamsAreClosedWhenAnswerNeverArrives() {
        when(config.answerTimeout()).thenReturn(Duration.ofMillis(200));
        String messageId = ask();
        AnswerSubscriber subscriber = subscribe(messageId);
        verify(subscriber, timeout(5000)).onClose();
        assertThrows(ApiException.class, () -> subscribe(messageId));
    }

    @Test(timeout = 10_000L)
    public void errorAfterTimeoutIsStillStored() {
        when(config.answerTimeout()).thenReturn(Duration.ofMillis(200));
        String messageId = ask();
        verify(subscribe(messageId), timeout(5000)).onClose();
        handler().onError(new RuntimeException("expected"));
        verify(history).putMessage(eq(messageId), eq("convo"), eq(AuthorTypeEnum.ALERT), any());
    }

    @Test
    public void errorAfterStoredAnswerDoesNotReplaceIt() {
        String messageId = ask();
        doThrow(new RuntimeException("expected")).when(memory).add(any(), isA(AiMessage.class));
        handler().onComplete(response(AiMessage.from("answer"), 1));
        verify(history, never()).putMessage(eq(messageId), any(), eq(AuthorTypeEnum.ALERT), any());
    }

    @Test(timeout = 10_000L)
    public void answerTimeoutFitsConfiguredModelTimeout() {
        when(config.answerTimeout()).thenReturn(Duration.ofMillis(100));
        when(config.timeout()).thenReturn(Duration.ofSeconds(1));
        AnswerSubscriber subscriber = subscribe(ask());
        verify(subscriber, after(1000).never()).onClose();
        verify(subscriber, timeout(5000)).onClose();
    }

    @Test
    public void openStreamsAreLimitedPerAccountAndReleased() {
        String messageId = ask();
        subscribe(messageId);
        subscribe(messageId);
        ApiException ex = assertThrows(ApiException.class, () -> subscribe(messageId));
        assertEquals(429, ex.getStatus().getStatusCode());

        handler().onComplete(response(AiMessage.from("answer"), 1));
        String nextMessageId = ask();
        subscribe(nextMessageId);
        subscribe(nextMessageId);
    }

    @Test
    public void questionIsSentOnce() {
        when(memory.messages("convo")).thenReturn(List.of(UserMessage.from("question")));
        ask();
        assertEquals(List.of(SystemMessage.from("system"), UserMessage.from("question")), sentMessages(1));
    }

    @Test
    public void questionEvictedFromMemoryIsStillSent() {
        when(memory.messages("convo")).thenReturn(List.of());
        ask();
        assertEquals(List.of(SystemMessage.from("system"), UserMessage.from("question")), sentMessages(1));
    }

    @Test
    public void toolCallsPerRoundAreLimitedButAllAnswered() {
        ask();
        List<ToolExecutionRequest> requests = IntStream.range(0, 5)
                .mapToObj(i -> ToolExecutionRequest.builder().id("id" + i).name("searchPosts").arguments("{}").build())
                .collect(Collectors.toList());
        handler().onComplete(response(AiMessage.from(requests), 1));

        verify(tooling, times(3)).runTool(eq("project"), any());
        assertEquals(List.of("id0", "id1", "id2", "id3", "id4"), sentMessages(2).stream()
                .filter(ToolExecutionResultMessage.class::isInstance)
                .map(message -> ((ToolExecutionResultMessage) message).id())
                .collect(Collectors.toList()));
    }

    @Test
    public void modelAnswersWithoutToolsAfterLastRound() {
        when(config.maxToolRounds()).thenReturn(2);
        ToolSpecification tool = ToolSpecification.builder().name("searchPosts").build();
        when(tooling.getTools()).thenReturn(ImmutableList.of(tool));
        String messageId = ask();
        AiMessage toolRequest = AiMessage.from(ToolExecutionRequest.builder().id("id").name("searchPosts").arguments("{}").build());
        handler().onComplete(response(toolRequest, 1));
        handler().onComplete(response(toolRequest, 1));
        ArgumentCaptor<List<ToolSpecification>> tools = ArgumentCaptor.forClass(List.class);
        verify(model, times(3)).generate(anyList(), tools.capture(), any(StreamingResponseHandler.class));
        assertEquals(List.of(List.of(tool), List.of(tool), List.of()), tools.getAllValues());

        handler().onComplete(response(AiMessage.from("answer"), 1));
        verify(history).putMessage(eq(messageId), eq("convo"), eq(AuthorTypeEnum.AI), eq("answer"), any(), any());
    }

    @Test
    public void toolResultsAreLimitedInTotal() {
        when(config.maxToolTokensPerAnswer()).thenReturn(150);
        when(tooling.runTool(any(), any())).thenAnswer(i -> ToolExecution.builder()
                .request(i.getArgument(1)).result("word ".repeat(100)).build());
        ask();
        handler().onComplete(response(AiMessage.from(IntStream.range(0, 2)
                .mapToObj(i -> ToolExecutionRequest.builder().id("id" + i).name("searchPosts").arguments("{}").build())
                .collect(Collectors.toList())), 1));
        List<String> results = sentMessages(2).stream()
                .filter(ToolExecutionResultMessage.class::isInstance)
                .map(ChatMessage::text)
                .collect(Collectors.toList());
        assertEquals("word ".repeat(100), results.get(0));
        assertTrue(results.get(1), results.get(1).startsWith("Left out"));
    }

    @Test(timeout = 10_000L)
    public void pendingAnswersOfProjectOwnerAreLimitedUntilGenerated() throws Exception {
        when(config.maxPendingAnswersPerOwner()).thenReturn(2);
        when(config.answerTimeout()).thenReturn(Duration.ofMillis(50));
        ask();
        StreamingResponseHandler<AiMessage> first = handler();
        String messageId = ask();
        StreamingResponseHandler<AiMessage> second = handler();
        // Still generating after streams have timed out
        AnswerSubscriber subscriber = subscribe(messageId);
        verify(subscriber, timeout(5000)).onClose();
        assertEquals(429, assertThrows(ApiException.class, this::ask).getStatus().getStatusCode());
        assertEquals(429, assertThrows(ApiException.class, () -> store.checkCanAsk("project")).getStatus().getStatusCode());

        first.onComplete(response(AiMessage.from("answer"), 1));
        ask();
        assertThrows(ApiException.class, this::ask);
        second.onError(new RuntimeException("expected"));
        doThrow(new RuntimeException("expected")).when(memory).add(any(), any());
        assertThrows(RuntimeException.class, this::ask);
        doNothing().when(memory).add(any(), any());
        ask();
        assertThrows(ApiException.class, this::ask);

        inject("env", Environment.PRODUCTION_SELF_HOST);
        ask();
    }

    @Test
    public void pendingMessageIsFoundByConvo() {
        assertEquals(Optional.empty(), store.getPendingMessageId("project", "convo"));
        String messageId = ask();
        assertEquals(Optional.of(messageId), store.getPendingMessageId("project", "convo"));
        assertEquals(Optional.empty(), store.getPendingMessageId("project", "other"));
        assertEquals(Optional.empty(), store.getPendingMessageId("other", "convo"));
        handler().onComplete(response(AiMessage.from("answer"), 1));
        assertEquals(Optional.empty(), store.getPendingMessageId("project", "convo"));
    }

    @Test
    public void dailyTokensOfProjectOwnerAreLimitedExceptWhenSelfHosted() throws Exception {
        ask();
        handler().onComplete(response(AiMessage.from("answer"), 99));
        ask();
        handler().onComplete(response(AiMessage.from("answer"), 1));
        ApiException ex = assertThrows(ApiException.class, this::ask);
        assertEquals(429, ex.getStatus().getStatusCode());

        inject("env", Environment.PRODUCTION_SELF_HOST);
        ask();
    }

    @Test
    public void deletedConvoIsNotWrittenBack() {
        String messageId = ask();
        AnswerSubscriber subscriber = subscribe(messageId);
        when(history.getConvo("project", "account", "convo")).thenReturn(Optional.empty());
        clearInvocations(memory);
        handler().onComplete(response(AiMessage.from("answer"), 1));
        verify(subscriber).onClose();
        verify(history, never()).putMessage(eq(messageId), any(), any(), any(), any(), any());
        verifyNoInteractions(memory);
    }

    private String ask() {
        return store.ask("project", "account", "convo", "question", Optional.empty()).getResponseMessageId();
    }

    private AnswerSubscriber subscribe(String messageId) {
        AnswerSubscriber subscriber = mock(AnswerSubscriber.class);
        store.awaitAnswer("project", "account", "convo", messageId, subscriber);
        return subscriber;
    }

    private StreamingResponseHandler<AiMessage> handler() {
        ArgumentCaptor<StreamingResponseHandler<AiMessage>> handler = ArgumentCaptor.forClass(StreamingResponseHandler.class);
        verify(model, atLeastOnce()).generate(anyList(), anyList(), handler.capture());
        return handler.getValue();
    }

    private List<ChatMessage> sentMessages(int calls) {
        ArgumentCaptor<List<ChatMessage>> messages = ArgumentCaptor.forClass(List.class);
        verify(model, times(calls)).generate(messages.capture(), anyList(), any(StreamingResponseHandler.class));
        return messages.getValue();
    }

    private Response<AiMessage> response(AiMessage message, int tokens) {
        return Response.from(message, new TokenUsage(tokens, 0));
    }

    private void inject(String name, Object value) throws Exception {
        Field field = LangChainLlmAgentStore.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(store, value);
    }
}
