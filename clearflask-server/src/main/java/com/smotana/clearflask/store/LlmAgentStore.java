package com.smotana.clearflask.store;

import com.smotana.clearflask.api.model.CreateMessageResponse;
import com.smotana.clearflask.store.LlmHistoryStore.MessageModel;

import java.util.Optional;

public interface LlmAgentStore {

    /**
     * Throws if a question cannot be asked at this time: AI is not enabled, the project owner is out of tokens or has too
     * many questions being answered.
     */
    void checkCanAsk(String projectId);

    /**
     * Ask a question to AI
     *
     * @return Message ID of the response. Use {@link #awaitAnswer} to retrieve it.
     */
    CreateMessageResponse ask(String projectId,
            String accountId,
            String convoId,
            String question,
            Optional<String> promptOverrideOpt);

    /**
     * Message ID of a response that is still being generated, if any.
     */
    Optional<String> getPendingMessageId(String projectId, String convoId);

    /**
     * Will asynchronously stream messages, otherwise will synchronously reply; always assume asynchronous.
     * Throws if the message neither exists nor is being generated, or if the account has too many open streams.
     */
    void awaitAnswer(String projectId, String accountId, String convoId, String messageId, AnswerSubscriber subscriber);

    /**
     * Similar to the LangChain StreamingResponseHandler, but differs in that the completed message may be an AI message
     * or an error message.
     */
    interface AnswerSubscriber {

        void onNext(String nextToken);

        /**
         * Called once the answer is available. May contain an AI message or a System message on error.
         */
        void onComplete(MessageModel message);

        /**
         * No further calls will be made. Always called for a subscriber accepted by {@link #awaitAnswer}, including
         * when the answer never arrived.
         */
        void onClose();
    }
}
