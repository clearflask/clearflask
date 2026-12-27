// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store;

import com.google.common.collect.ImmutableList;
import com.google.inject.Inject;
import com.kik.config.ice.ConfigSystem;
import com.smotana.clearflask.store.dynamo.InMemoryDynamoDbProvider;
import com.smotana.clearflask.store.dynamo.SingleTableProvider;
import com.smotana.clearflask.store.impl.DynamoLlmMemoryStore;
import com.smotana.clearflask.store.impl.LangChainLlmAgentStore;
import com.smotana.clearflask.testutil.AbstractTest;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import lombok.extern.slf4j.Slf4j;
import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;

@Slf4j
public class LlmMemoryStoreTest extends AbstractTest {

    @Inject
    private LlmMemoryStore store;

    @Override
    protected void configure() {
        super.configure();

        install(DynamoLlmMemoryStore.module());
        install(InMemoryDynamoDbProvider.module());
        install(SingleTableProvider.module());
        install(ConfigSystem.configModule(LangChainLlmAgentStore.Config.class));
    }

    @Test(timeout = 30_000L)
    public void test() throws Exception {
        ChatMessage m1 = new AiMessage("some ai text");
        ChatMessage m2 = new UserMessage("some user text");
        ChatMessage m3 = new UserMessage("some other user text");
        store.add("c1", m1);
        store.add("c1", m2);
        store.add("c2", m3);

        assertEquals(List.of(m1, m2), store.messages("c1"));
        assertEquals(List.of(m3), store.messages("c2"));
        assertEquals(List.of(), store.messages("c3"));

        store.delete("c1");
        assertEquals(List.of(), store.messages("c1"));
        assertEquals(List.of(m3), store.messages("c2"));
    }

    @Test(timeout = 30_000L)
    public void toolResultsAreEvictedBeforeText() throws Exception {
        List<ChatMessage> text = List.of(new UserMessage("only enterprise"), new AiMessage("ok"), new UserMessage("overview"));
        store.addAll("c1", text);
        List<ChatMessage> small = toolMessages("small", "word ".repeat(200));
        store.addAll("c1", small);
        assertEquals(ImmutableList.builder().addAll(text).addAll(small).build(), store.messages("c1"));

        // The oldest go first
        List<ChatMessage> large = toolMessages("large", "word ".repeat(9_850));
        store.addAll("c1", large);
        assertEquals(ImmutableList.builder().addAll(text).addAll(large).build(), store.messages("c1"));

        store.addAll("c1", toolMessages("too large", "word ".repeat(12_000)));
        store.add("c1", new AiMessage("answer"));
        assertEquals(ImmutableList.builder().addAll(text).add(new AiMessage("answer")).build(), store.messages("c1"));

        store.add("c1", new UserMessage("word ".repeat(9_990)));
        assertEquals(2, store.messages("c1").size());
    }

    @Test(timeout = 30_000L)
    public void malformedToolArgumentsAreAccepted() throws Exception {
        List<ChatMessage> messages = List.of(AiMessage.from(
                ToolExecutionRequest.builder().id("1").name("searchPosts").arguments("{\"search\":null}").build(),
                ToolExecutionRequest.builder().id("2").name("searchPosts").arguments("{\"search\":").build()));
        store.addAll("c1", messages);
        assertEquals(messages, store.messages("c1"));
    }

    private List<ChatMessage> toolMessages(String id, String result) {
        ToolExecutionRequest request = ToolExecutionRequest.builder().id(id).name("searchPosts").arguments("{}").build();
        return List.of(AiMessage.from(request), ToolExecutionResultMessage.from(request, result));
    }
}
