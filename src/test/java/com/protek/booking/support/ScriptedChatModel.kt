package com.protek.booking.support

import dev.langchain4j.data.message.AiMessage
import dev.langchain4j.model.chat.ChatModel
import dev.langchain4j.model.chat.request.ChatRequest
import dev.langchain4j.model.chat.response.ChatResponse
import jakarta.annotation.Priority
import jakarta.enterprise.context.ApplicationScoped
import jakarta.enterprise.inject.Alternative
import java.util.*
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.function.Function

/** Only the model is scripted. An unexpected second call must fail the test. */
@Alternative
@Priority(1)
@ApplicationScoped
class ScriptedChatModel : ChatModel {

    companion object {
        /** `@JvmField`, so `ChatAssistantTest`'s `ScriptedChatModel.SCRIPT.add(...)` is still a static field. */
        @JvmField
        val SCRIPT: Deque<Function<ChatRequest, AiMessage>> = ConcurrentLinkedDeque()
    }

    override fun doChat(request: ChatRequest): ChatResponse {
        val step = SCRIPT.poll()
        val message = step?.apply(request) ?: throw AssertionError("Unexpected model call")
        return ChatResponse.builder().aiMessage(message).build()
    }
}
