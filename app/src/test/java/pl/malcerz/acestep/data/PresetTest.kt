package pl.malcerz.acestep.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PresetTest {
    private val song = Preset(
        caption = "energetic rock, \"żeński\" wokal", lyrics = "[Verse]\nJadę przez miasto", instrumental = false,
        language = "pl", bpm = 120, keyscale = "Bb major", timesignature = "4", durationSeconds = 90, seed = 4294967295,
        steps = 12, sampling = LmSampling(1.0, 0.95, 40, 2.5), audioCodes = listOf(0, 123, 63999),
    )

    @Test
    fun roundTrip() {
        val json = song.toJson(Synth.XL_TURBO, Composer.MEDIUM)
        assertEquals(song, Preset.fromJson(json))
        // Ten plik CI podaje prawdziwemu load_metadata() z wersji komputerowej.
        File("build/preset.json").apply { parentFile?.mkdirs() }.writeText(json)
    }

    @Test
    fun instrumentalRoundTrip() {
        val p = song.copy(instrumental = true, lyrics = "", language = "", audioCodes = emptyList(), seed = -1)
        val json = p.toJson(Synth.TURBO, Composer.LARGE)
        assertEquals("[Instrumental]", JSONObject(json).getString("lyrics"))
        assertEquals("unknown", JSONObject(json).getString("vocal_language"))
        assertEquals(p, Preset.fromJson(json))
    }

    @Test
    fun desktopFile() {
        val p = Preset.fromJson(
            """{"task_type":"text2music","caption":"pop","lyrics":"[Chorus]\nla","vocal_language":"unknown","bpm":null,
            "keyscale":"B♭ Major","timesignature":"","duration":-1.0,"seed":"7,8","inference_steps":8,"lm_top_p":0.9,
            "audio_codes":"<|audio_code_5|><|audio_code_6|>","cot_bpm":99,"timesteps":null}""",
        )
        assertEquals("Bb major", p.keyscale)
        assertEquals("", p.language)
        assertEquals(0, p.bpm)
        assertEquals(0, p.durationSeconds)
        assertEquals(7L, p.seed)
        assertEquals(listOf(5, 6), p.audioCodes)
        assertFalse(p.instrumental)
    }

    @Test
    fun desktopExample() {
        val p = Preset.fromJson("""{"think":true,"caption":"rock","lyrics":"[Intro]","bpm":"100","duration":160,"keyscale":"B minor","language":"zh","timesignature":"4"}""")
        assertEquals("zh", p.language)
        assertEquals(100, p.bpm)
        assertEquals(160, p.durationSeconds)
        assertEquals("4", p.timesignature)
        assertEquals(-1L, p.seed)
    }

    @Test
    fun rejectsOtherFiles() {
        for (bad in listOf("", "RIFF", "[]", "{}", """{"caption":"x","task_type":"cover"}""")) {
            val e = assertThrows(IllegalArgumentException::class.java) { Preset.fromJson(bad) }
            assertTrue(e.message!!.isNotBlank())
        }
    }
}
