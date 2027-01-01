package me.rerere.rikkahub.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class AIIconMatcherTest {

    @Test
    fun `removed sponsor providers do not match custom sponsor icons`() {
        listOf(
            "Sean AI",
            "STA1N API",
            "NaAPI",
            "新希望",
            "砂糖酒馆",
            "小力孩文游AI",
            "AiHubMix",
            "302.AI",
        ).forEach { name ->
            assertEquals(name, null, computeAIIconByName(name))
        }
    }

    @Test
    fun `thinking machines models match thinking machines icon`() {
        listOf(
            "Inkling-2-Mini",
            "thinkingmachines/inkling-2",
            "Thinking Machines",
        ).forEach { name ->
            assertEquals(name, "thinkingmachines.svg", computeAIIconByName(name))
        }
    }

    @Test
    fun `ling and ring models match ling icon`() {
        listOf(
            "Ling-1T",
            "ling-flash-2.0",
            "inclusionAI/Ling-mini-2.0",
            "Ring-1T",
            "inclusionAI/Ring-flash-2.0",
            "ring 2",
            "百灵",
        ).forEach { name ->
            assertEquals(name, "ling.png", computeAIIconByName(name))
        }
    }

    @Test
    fun `words containing ling or ring do not match ling icon`() {
        listOf(
            "Inkling-2-Mini",
            "spring-model",
            "scoring-v1",
            "kling-v2",
            "lingo-7b",
        ).forEach { name ->
            assertNotEquals(name, "ling.png", computeAIIconByName(name))
        }
    }

    @Test
    fun `anysearch service matches anysearch icon`() {
        assertEquals("anysearch-color.svg", computeAIIconByName("AnySearch"))
    }
}
