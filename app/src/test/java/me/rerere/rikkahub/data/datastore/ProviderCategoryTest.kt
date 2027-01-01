package me.rerere.rikkahub.data.datastore

import me.rerere.ai.provider.ProviderSetting
import org.junit.Assert.assertEquals
import org.junit.Test

class ProviderCategoryTest {
    @Test
    fun `every built-in provider has a category`() {
        val missing = DEFAULT_PROVIDERS
            .filter { it.category == ProviderCategory.CUSTOM }
            .map { it.name }

        assertEquals(emptyList<String>(), missing)
    }

    @Test
    fun `user added provider is custom even when named like a built-in one`() {
        assertEquals(ProviderCategory.CUSTOM, ProviderSetting.OpenAI(name = "OpenAI").category)
    }

    @Test
    fun `removed legacy sponsor provider falls back to custom category`() {
        val legacySponsor = ProviderSetting.OpenAI(
            id = kotlin.uuid.Uuid.parse("3de58b04-7ac6-4f25-8880-2e2638aeb1d6"),
            name = "STA1N API🍪",
        )
        assertEquals(ProviderCategory.CUSTOM, legacySponsor.category)
    }
}
