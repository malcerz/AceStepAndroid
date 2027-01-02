package pl.malcerz.acestep.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import pl.malcerz.acestep.data.Composer
import pl.malcerz.acestep.data.Synth
import kotlin.math.abs

class ProgressTest {
    private fun plan(seconds: Int = 90, composer: Composer = Composer.MEDIUM, synth: Synth = Synth.XL_TURBO, composes: Boolean = true, textOnly: Boolean = false) =
        JobPlan(Backend.NPU, composer, synth, seconds, synth.steps, composes, true, textOnly, 300)

    /** Zgłoszenia jak z silnika, z podanym tempem. Zwraca (czas, postęp) co sekundę oraz czas końca. */
    private fun simulate(p: JobPlan, t: Timings, token: Long = 60, step: Long = 2500, vae: Long = 27_000, meta: Int = 340): Pair<List<JobProgress>, Long> {
        val tracker = ProgressTracker(p, t, 0)
        val seen = mutableListOf<JobProgress>()
        var now = 0L
        fun advance(ms: Long) { repeat((ms / 100).toInt()) { now += 100; if (now % 1000 == 0L) seen += tracker.snapshot(now) } }
        fun report(s: String, i: Int, n: Int) = tracker.onReport(s, i, n, now)
        advance(1000)
        if (p.composes) {
            report("lm", 0, 1); advance(5000)
            var i = 0
            while (i < meta) { report("lm", i + 1, -1); advance(token * 10); i += 10 }
            i = 0
            val codes = p.audioSeconds * 5
            while (i < codes) { report("lm", i + 1, codes + 100); advance(token * 10); i += 10 }
            report("lm", 1, 1)
        }
        advance(8000)
        repeat(p.steps) { report("dit", it, p.steps); advance(step) }
        report("dit", p.steps, p.steps)
        report("vae", 0, 1); advance(1000)
        repeat(50) { report("vae", it + 1, 51); advance(vae / 50) }
        report("vae", 1, 1)
        tracker.finish(now)
        assertTrue(tracker.snapshot(now).stages.all { it.done })
        return seen to now
    }

    @Test
    fun barNeverGoesBackAndReachesTheEnd() {
        val (seen, _) = simulate(plan(), Timings())
        seen.zipWithNext { a, b -> assertTrue("${a.fraction} -> ${b.fraction}", b.fraction >= a.fraction) }
        assertTrue(seen.last().fraction > 0.9f)
        assertTrue(seen.first().fraction < 0.1f)
        assertEquals(Stage.entries.toList(), seen.first().stages.map { it.stage })
    }

    @Test
    fun learnsFromPreviousSong() {
        val t = Timings()
        simulate(plan(60), t)
        // Inna długość utworu, te same modele.
        val (seen, end) = simulate(plan(120), t, step = 2500 * 130 / 70, vae = 54_000)
        seen.forEachIndexed { i, p ->
            val estimate = p.elapsedMs + p.remainingMs
            assertTrue("sekunda ${i + 1}: $estimate zamiast $end", abs(estimate - end) < end * 0.12)
        }
    }

    @Test
    fun correctsItselfWithoutHistory() {
        // Trzy razy wolniej, niż zakładają wartości startowe.
        val (seen, end) = simulate(plan(), Timings(), token = 160, step = 6000, vae = 80_000)
        val half = seen.first { it.elapsedMs > end / 2 }
        assertTrue(abs(half.elapsedMs + half.remainingMs - end) < end * 0.35)
    }

    @Test
    fun changingModelKeepsOtherMeasurements() {
        val t = Timings()
        simulate(plan(), t)
        val before = t.all()
        simulate(plan(composer = Composer.SMALL), t, token = 20)
        assertEquals(before["NPU.lm.MEDIUM.unit"], t.all()["NPU.lm.MEDIUM.unit"])
        assertTrue(t.all().getValue("NPU.lm.SMALL.unit") < 40)
    }

    @Test
    fun importedCompositionSkipsComposer() {
        val (seen, _) = simulate(plan(composes = false), Timings())
        assertEquals(listOf(Stage.LOAD, Stage.DIT, Stage.VAE), seen.last().stages.map { it.stage })
    }

    @Test
    fun textOnlyHasTwoStages() {
        val tracker = ProgressTracker(plan(textOnly = true), Timings(), 0)
        tracker.onReport("lm", 0, -1, 1000)
        for (i in 1..2000 step 8) tracker.onReport("lm", i, -1, 5000L + i * 50)
        val p = tracker.snapshot(106_000)
        assertEquals(listOf(Stage.LOAD, Stage.LM), p.stages.map { it.stage })
        assertTrue(p.remainingMs > 0)
    }
}
