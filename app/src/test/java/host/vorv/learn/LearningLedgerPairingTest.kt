package host.vorv.learn

import host.vorv.ChatMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A-268 — the pairing rule that decides which persisted chat message becomes a
 * training pair.
 *
 * The bug: `recordLearning` ran for every persisted message, so a busy echo of
 * "stop" became `lastUserText`, and the running task's answer was recorded with
 * "stop" as its prompt. The rule tested here is that a message which is not a
 * turn (a busy echo, a canned hint, a boot note) contributes nothing.
 *
 * This exercises the pure rule; the call sites that set `learnable = false` are
 * covered by compilation and review, not by a test.
 */
class LearningLedgerPairingTest {

    @Test
    fun `a busy echo is not a turn and never becomes a prompt`() {
        assertNull(
            LearningLedger.pairFor(
                role = "user",
                content = "stop",
                learnable = false,
                lastUserText = "build the app",
                lastAssistantText = null,
            )
        )
    }

    @Test
    fun `a canned hint never becomes a training answer`() {
        assertNull(
            LearningLedger.pairFor(
                role = "assistant",
                content = "I'm still working on the previous task.",
                learnable = false,
                lastUserText = "stop",
                lastAssistantText = null,
            )
        )
    }

    @Test
    fun `the task's answer pairs with the task prompt, not with the stop echo`() {
        // The echo is skipped, so lastUserText is still the prompt of the task
        // that is running — which is the answer's real input.
        val answer = LearningLedger.pairFor(
            role = "assistant",
            content = "the app is built",
            learnable = true,
            lastUserText = "build the app",
            lastAssistantText = null,
        )!!
        assertEquals(LearningLedger.Kind.CHAT_ASSISTANT, answer.kind)
        assertEquals("build the app", answer.input)
        assertEquals("the app is built", answer.output)
    }

    @Test
    fun `a real user turn still records, and a no after an answer is a correction`() {
        val user = LearningLedger.pairFor(
            role = "user",
            content = "build the app",
            learnable = true,
            lastUserText = null,
            lastAssistantText = null,
        )!!
        assertEquals(LearningLedger.Kind.CHAT_USER, user.kind)
        assertEquals("build the app", user.input)

        val correction = LearningLedger.pairFor(
            role = "user",
            content = "no, use the release build",
            learnable = true,
            lastUserText = "build the app",
            lastAssistantText = "I ran assembleDebug",
        )!!
        assertEquals(LearningLedger.Kind.CORRECTION, correction.kind)
        assertEquals("I ran assembleDebug", correction.input)
        assertEquals("no, use the release build", correction.output)
    }

    @Test
    fun `a boot self-diagnosis note is not a turn`() {
        assertNull(
            LearningLedger.pairFor(
                role = "assistant",
                content = "I crashed last session. I'm reading my own crash reports now.",
                learnable = false,
                lastUserText = null,
                lastAssistantText = null,
            )
        )
    }

    @Test
    fun `a chat message is learnable unless the call site says otherwise`() {
        assertTrue(ChatMessage(role = "user", content = "hello").learnable)
        assertFalse(ChatMessage(role = "user", content = "stop", learnable = false).learnable)
    }
}
