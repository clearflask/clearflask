// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store;

import com.google.common.collect.ImmutableList;
import com.google.inject.Inject;
import com.kik.config.ice.ConfigSystem;
import com.smotana.clearflask.store.LlmHistoryStore.ConvoModel;
import com.smotana.clearflask.store.LlmHistoryStore.MessageModel;
import com.smotana.clearflask.store.dynamo.InMemoryDynamoDbProvider;
import com.smotana.clearflask.store.dynamo.SingleTableProvider;
import com.smotana.clearflask.store.impl.DynamoLlmHistoryStore;
import com.smotana.clearflask.store.impl.DynamoLlmMemoryStore;
import com.smotana.clearflask.store.impl.LangChainLlmAgentStore;
import com.smotana.clearflask.testutil.AbstractTest;
import dev.langchain4j.data.message.UserMessage;
import lombok.extern.slf4j.Slf4j;
import org.junit.Test;

import java.util.List;
import java.util.Optional;

import static com.smotana.clearflask.api.model.ConvoMessage.AuthorTypeEnum.USER;
import static org.junit.Assert.assertEquals;

@Slf4j
public class LlmHistoryStoreTest extends AbstractTest {

    @Inject
    private LlmHistoryStore store;
    @Inject
    private LlmMemoryStore memoryStore;

    @Override
    protected void configure() {
        super.configure();

        install(DynamoLlmHistoryStore.module());
        install(DynamoLlmMemoryStore.module());
        install(InMemoryDynamoDbProvider.module());
        install(SingleTableProvider.module());
        install(ConfigSystem.configModule(LangChainLlmAgentStore.Config.class));
    }

    @Test(timeout = 30_000L)
    public void onlyOwnerCanDeleteConvo() throws Exception {
        ConvoModel convo = store.createConvo("p1", "u1", "t1");
        MessageModel message = store.putMessage(store.genMessageId(), convo.getConvoId(), USER, "content");
        UserMessage memoryMessage = UserMessage.from("content");
        memoryStore.add(convo.getConvoId(), memoryMessage);

        store.deleteConvo("p1", "u2", convo.getConvoId());
        store.deleteConvo("p2", "u1", convo.getConvoId());
        assertEquals(ImmutableList.of(message), store.getMessages(convo.getConvoId()));
        assertEquals(List.of(memoryMessage), memoryStore.messages(convo.getConvoId()));
        assertEquals(Optional.of(convo), store.getConvo("p1", "u1", convo.getConvoId()));

        store.deleteConvo("p1", "u1", convo.getConvoId());
        assertEquals(ImmutableList.of(), store.getMessages(convo.getConvoId()));
        assertEquals(List.of(), memoryStore.messages(convo.getConvoId()));
        assertEquals(Optional.empty(), store.getConvo("p1", "u1", convo.getConvoId()));
    }

    @Test(timeout = 30_000L)
    public void deleteForProjectClearsAllAdmins() throws Exception {
        ConvoModel convo1 = store.createConvo("p1", "u1", "t1");
        ConvoModel convo2 = store.createConvo("p1", "u2", "t2");
        ConvoModel convoOther = store.createConvo("p2", "u1", "t3");
        for (ConvoModel convo : List.of(convo1, convo2, convoOther)) {
            store.putMessage(store.genMessageId(), convo.getConvoId(), USER, "content");
            memoryStore.add(convo.getConvoId(), UserMessage.from("content"));
        }

        store.deleteForProject("p1");

        for (ConvoModel convo : List.of(convo1, convo2)) {
            assertEquals(ImmutableList.of(), store.listConvos("p1", convo.getUserId()));
            assertEquals(ImmutableList.of(), store.getMessages(convo.getConvoId()));
            assertEquals(List.of(), memoryStore.messages(convo.getConvoId()));
        }
        assertEquals(1, store.getMessages(convoOther.getConvoId()).size());
        assertEquals(1, memoryStore.messages(convoOther.getConvoId()).size());
    }
}
