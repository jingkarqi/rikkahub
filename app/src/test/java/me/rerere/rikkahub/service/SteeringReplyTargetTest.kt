package me.rerere.rikkahub.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.datastore.DisplaySetting
import me.rerere.rikkahub.data.datastore.MessageSendMode
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.uuid.Uuid

class SteeringReplyTargetTest {
    @Test
    fun `resumes pending approved tool node before answering trailing steering message`() {
        val approvedTool = UIMessagePart.Tool(
            toolCallId = "call-1",
            toolName = "workspace_shell",
            input = """{"command":"sleep 5"}""",
            approvalState = ToolApprovalState.Approved,
        )
        val assistantNode = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(approvedTool)).toMessageNode()
        val conversation = Conversation.ofId(Uuid.random()).copy(
            messageNodes = listOf(
                UIMessage.user("run sleep").toMessageNode(),
                assistantNode,
                UIMessage.user("hello steer").toMessageNode(),
            )
        )

        val target = resolveReplyTarget(conversation, regenerateNodeId = null)

        assertEquals(assistantNode.id, target.nodeId)
        assertEquals(assistantNode.currentMessage.id, target.continuedMessageId)
        assertEquals(2, target.history.size)
        assertEquals(MessageRole.ASSISTANT, target.history.last().role)
    }

    @Test
    fun `starts a new reply node with tool result followed by steering message once tools finish`() {
        val executedTool = UIMessagePart.Tool(
            toolCallId = "call-1",
            toolName = "workspace_shell",
            input = """{"command":"sleep 5"}""",
            output = listOf(UIMessagePart.Text("done")),
            approvalState = ToolApprovalState.Approved,
        )
        val assistantNode = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(executedTool)).toMessageNode()
        val steeringNode = UIMessage.user("hello steer").toMessageNode()
        val conversation = Conversation.ofId(Uuid.random()).copy(
            messageNodes = listOf(
                UIMessage.user("run sleep").toMessageNode(),
                assistantNode,
                steeringNode,
            )
        )

        val target = resolveReplyTarget(conversation, regenerateNodeId = null)

        assertNotEquals(assistantNode.id, target.nodeId)
        assertNull(target.continuedMessageId)
        assertEquals(
            listOf(MessageRole.USER, MessageRole.ASSISTANT, MessageRole.USER),
            target.history.map { it.role },
        )
        assertEquals("hello steer", target.history.last().toText())
    }

    @Test
    fun `message send mode defaults to queue and round trips through json`() {
        assertEquals(MessageSendMode.QUEUE, DisplaySetting().messageSendMode)

        val encoded = Json.encodeToString(DisplaySetting(messageSendMode = MessageSendMode.STEER))
        val decoded = Json.decodeFromString<DisplaySetting>(encoded)

        assertEquals(MessageSendMode.STEER, decoded.messageSendMode)
    }

    @Test
    fun `replacing or finishing a session job clears steering flags`() = runBlocking {
        val id = Uuid.random()
        val store = object : ConversationStore {
            override suspend fun prepareWrite(): (Conversation) -> Conversation = { it }
            override suspend fun write(previous: Conversation?, current: Conversation) = Unit
        }
        val session = ConversationSession(id, Conversation.ofId(id), this, store, {})
        val firstGate = CompletableDeferred<Unit>()
        val secondGate = CompletableDeferred<Unit>()
        val firstJob = launch(start = CoroutineStart.LAZY) { firstGate.await() }
        val secondJob = launch(start = CoroutineStart.LAZY) { secondGate.await() }

        session.setJob(firstJob)
        session.canSteerCurrentTurn = true
        session.firstSteerNodeId = Uuid.random()

        // 新任务替换旧任务时立即清掉上一轮的引导标记，防止窗口期误插
        session.setJob(secondJob, cancelPrevious = true)
        assertFalse(session.canSteerCurrentTurn)
        assertNull(session.firstSteerNodeId)

        session.canSteerCurrentTurn = true
        session.firstSteerNodeId = Uuid.random()
        secondGate.complete(Unit)
        secondJob.join()

        assertFalse(session.canSteerCurrentTurn)
        assertNull(session.firstSteerNodeId)
    }
}
