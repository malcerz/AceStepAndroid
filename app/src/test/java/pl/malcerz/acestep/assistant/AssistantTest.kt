package pl.malcerz.acestep.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import pl.malcerz.acestep.data.ModelStore

class AssistantTest {
    @Test
    fun parseStats() {
        val stats = parseAssistantStats(
            """
            devices=HTP0:0,HTP0:1
            loadMs=12345.6
            ttftMs=250.0
            prefillTokPerSec=321.50
            decodeTokPerSec=18.25
            totalMs=5000.0
            promptTokens=42
            generatedTokens=100
            cpuLogMentions=7
            cpuFallbackMentions=2
            cancelled=1
            nieznanyKlucz=ignorowany
            linia bez znaku rownosci
            """.trimIndent(),
        )
        assertEquals("HTP0:0,HTP0:1", stats.devices)
        assertEquals(12345.6, stats.loadMs, 0.001)
        assertEquals(250.0, stats.ttftMs, 0.001)
        assertEquals(321.5, stats.prefillTokPerSec, 0.001)
        assertEquals(18.25, stats.decodeTokPerSec, 0.001)
        assertEquals(5000.0, stats.totalMs, 0.001)
        assertEquals(42L, stats.promptTokens)
        assertEquals(100L, stats.generatedTokens)
        assertEquals(7L, stats.cpuLogMentions)
        assertEquals(2L, stats.cpuFallbackMentions)
        assertTrue(stats.cancelled)
    }

    @Test
    fun parseStatsEmptyAndGarbage() {
        val empty = parseAssistantStats("")
        assertEquals(AssistantStats(), empty)
        val garbage = parseAssistantStats("loadMs=abc\npromptTokens=\ncancelled=0")
        assertEquals(0.0, garbage.loadMs, 0.0)
        assertEquals(0L, garbage.promptTokens)
        assertFalse(garbage.cancelled)
    }

    @Test
    fun parseBackendInfo() {
        val info = parseAssistantBackendInfo(
            "devices=HTP0:0,HTP0:1\nmodel=qwen3 4B Q8_0\nlayers=36\nctx=4096\n" +
                "loadMs=999.5\navailableDevices=CPU,HTP0:0,HTP0:1\n",
        )
        assertEquals("HTP0:0,HTP0:1", info.devices)
        assertEquals("qwen3 4B Q8_0", info.model)
        assertEquals(36, info.layers)
        assertEquals(4096, info.ctx)
        assertEquals(999.5, info.loadMs, 0.001)
        assertEquals("CPU,HTP0:0,HTP0:1", info.availableDevices)
        assertEquals(AssistantBackendInfo(), parseAssistantBackendInfo(""))
    }

    @Test
    fun promptChatMl() {
        val prompt = AssistantPrompt.build(ChatTemplate.CHATML, "System.", "Pytanie?")
        assertEquals(
            "<|im_start|>system\nSystem.<|im_end|>\n" +
                "<|im_start|>user\nPytanie?<|im_end|>\n" +
                "<|im_start|>assistant\n",
            prompt,
        )
    }

    @Test
    fun spikePromptUsesModelTemplateAndPolishSystem() {
        for (model in AssistantModels.ALL) {
            val prompt = AssistantPrompt.spike(model, "  Napisz refren o Gdańsku.  ")
            assertTrue(prompt.startsWith("<|im_start|>system\n"))
            assertTrue(AssistantPrompt.SYSTEM_PL in prompt)
            assertTrue("<|im_start|>user\nNapisz refren o Gdańsku.<|im_end|>" in prompt)
            assertTrue(prompt.endsWith("<|im_start|>assistant\n"))
        }
    }

    @Test
    fun ramGuard() {
        val weights = 4_280_405_600L
        val kv = 144L * 1024 * 4096
        val required = weights + kv + AssistantRam.MARGIN_BYTES

        val enough = AssistantRam.check(weights, 144L * 1024, 4096, required)
        assertTrue(enough.ok)
        assertEquals(required, enough.requiredBytes)
        assertEquals("", enough.message)

        val tooLittle = AssistantRam.check(weights, 144L * 1024, 4096, required - 1)
        assertFalse(tooLittle.ok)
        assertTrue("Za mało wolnego RAM-u" in tooLittle.message)

        // Dłuższy kontekst to większy cache KV i większe wymaganie.
        val longer = AssistantRam.check(weights, 144L * 1024, 8192, required)
        assertFalse(longer.ok)
        assertEquals(required + kv, longer.requiredBytes)
    }

    @Test
    fun ramGuardForModels() {
        val qwen = AssistantRam.check(AssistantModels.QWEN3_4B, 4096, 16_000_000_000L)
        assertTrue(qwen.ok)
        val bielik = AssistantRam.check(AssistantModels.BIELIK_45B, 4096, 6_000_000_000L)
        assertFalse(bielik.ok)
    }

    @Test
    fun utf8StreamSplitAcrossPieces() {
        val decoder = Utf8StreamDecoder()
        val bytes = "Zażółć gęślą jaźń 🎵".encodeToByteArray()
        val out = StringBuilder()
        // Po jednym bajcie: każdy znak wielobajtowy jest dzielony.
        for (b in bytes) out.append(decoder.decode(byteArrayOf(b)))
        assertEquals("Zażółć gęślą jaźń 🎵", out.toString())
    }

    @Test
    fun utf8StreamResetDropsPending() {
        val decoder = Utf8StreamDecoder()
        val partial = "ą".encodeToByteArray().copyOf(1)
        assertEquals("", decoder.decode(partial))
        decoder.reset()
        assertEquals("a", decoder.decode("a".encodeToByteArray()))
    }

    @Test
    fun modelSpecsArePinned() {
        assertEquals(2, AssistantModels.ALL.size)
        for (model in AssistantModels.ALL) {
            assertEquals(ModelStore.LLM_FOLDER, model.spec.folder)
            assertEquals(64, model.spec.sha256.length)
            assertTrue(model.spec.bytes > 4_000_000_000L)
            // URL przypięty do rewizji, nie do ruchomego main.
            assertTrue("/resolve/" in model.spec.url)
            assertFalse("/resolve/main/" in model.spec.url)
            assertTrue(model.spec.url.endsWith(model.spec.fileName))
            assertEquals("Apache-2.0", model.license)
        }
        val qwen = AssistantModels.QWEN3_4B
        assertEquals(4_280_405_600L, qwen.spec.bytes)
        assertEquals(4096, qwen.defaultCtx)
        assertEquals(0.7f, qwen.sampling.temperature)
        assertEquals(0.8f, qwen.sampling.topP)
        assertEquals(20, qwen.sampling.topK)
        val bielik = AssistantModels.BIELIK_45B
        assertEquals(5_061_215_424L, bielik.spec.bytes)
        assertEquals(0.7f, bielik.sampling.temperature)
        assertEquals(qwen, AssistantModels.byId(qwen.id))
        assertEquals(qwen, AssistantModels.byId("nie-ma-takiego"))
        assertEquals(qwen, AssistantModels.byId(null))
    }
}
