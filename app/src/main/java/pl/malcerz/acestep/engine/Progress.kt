package pl.malcerz.acestep.engine

import pl.malcerz.acestep.data.Composer
import pl.malcerz.acestep.data.Synth

enum class Stage(val label: String) {
    LOAD("Uruchamianie silnika"),
    LM("Kompozycja"),
    DIT("Synteza brzmienia"),
    VAE("Renderowanie dźwięku"),
}

/** [remainingMs] to szacunek; dla etapu zakończonego 0. */
data class StageProgress(val stage: Stage, val elapsedMs: Long, val remainingMs: Long, val done: Boolean) {
    val active get() = !done && elapsedMs > 0
    val fraction get() = when {
        done -> 1f
        elapsedMs <= 0 -> 0f
        else -> (elapsedMs.toFloat() / (elapsedMs + remainingMs).coerceAtLeast(1)).coerceAtMost(0.99f)
    }
}

data class JobProgress(val stages: List<StageProgress>, val elapsedMs: Long, val remainingMs: Long, val fraction: Float) {
    val current get() = stages.firstOrNull { !it.done } ?: stages.last()
}

/** Co ma zrobić silnik; od tego zależy lista etapów i ich długość. */
data class JobPlan(
    val backend: Backend,
    val composer: Composer,
    val synth: Synth,
    val audioSeconds: Int,
    val steps: Int,
    /** Kompozytor pracuje (nie wczytano gotowej kompozycji). */
    val composes: Boolean,
    /** Kompozytor dobiera też brakujące tempo, tonację, metrum albo język. */
    val fillsMetadata: Boolean,
    /** Samo rozszerzanie tekstu, bez dźwięku. */
    val textOnly: Boolean,
    val lyricsLength: Int,
    /** Modele są już w pamięci po poprzednim utworze. */
    val warm: Boolean = false,
) {
    val stages = when {
        textOnly -> listOf(Stage.LOAD, Stage.LM)
        composes -> Stage.entries.toList()
        else -> listOf(Stage.LOAD, Stage.DIT, Stage.VAE)
    }
}

/** Zmierzone tempo pracy tego telefonu. Każda wartość ma własny klucz, więc po zmianie jednego modelu reszta zostaje. */
class Timings(initial: Map<String, Double> = emptyMap()) {
    private val values = initial.toMutableMap()
    fun all(): Map<String, Double> = values.toMap()

    operator fun get(key: String, default: Double) = values[key] ?: default

    /** Nowy pomiar waży tyle co cała historia: telefon raz jest chłodny, raz nagrzany. */
    fun learn(key: String, value: Double) {
        if (!value.isFinite() || value < 0) return
        values[key] = values[key]?.let { (it + value) / 2 } ?: value
    }
}

/**
 * Składa zgłoszenia silnika w postęp całości i szacuje resztę. Każdy etap to rozruch (wczytanie modelu)
 * i jednakowe jednostki pracy: tokeny, kroki albo ułamek dźwięku. Start z pomiarów z poprzednich utworów,
 * potem coraz większą wagę ma bieżące tempo.
 */
class ProgressTracker(private val plan: JobPlan, private val timings: Timings, private val startMs: Long) {
    private class Run(val startMs: Long) {
        var firstUnits = 0.0
        var firstAt = -1L
        var units = 0.0
        var unitsAt = -1L
        var endMs = -1L
    }

    private val runs = mutableMapOf(Stage.LOAD to Run(startMs))
    private var current = Stage.LOAD
    private var bestFraction = 0f

    /** Tokeny pierwszej fazy kompozytora (metadane, opis, tekst). */
    private var metaTokens = 0
    private var codesPhase = false

    private val backendKey = plan.backend.name
    private val slow = if (plan.backend == Backend.NPU) 1.0 else 4.0
    private val temperature = if (plan.warm) ".warm" else ""
    private val lmKey = "${plan.composer.name}.${if (plan.textOnly) "text" else "meta"}"

    fun onReport(stage: String, step: Int, total: Int, now: Long) {
        when (stage) {
            "lm" -> when {
                plan.textOnly -> {
                    enter(Stage.LM, now)
                    if (step > 0) units(step.toDouble(), now)
                }
                total == 1 && step == 0 -> enter(Stage.LM, now)
                // Koniec kompozycji; wczytywanie syntezy należy już do następnego etapu.
                total == 1 -> enter(Stage.DIT, now)
                total <= 0 -> {
                    enter(Stage.LM, now)
                    if (step > 0) {
                        metaTokens = step
                        units(step.toDouble(), now)
                    }
                }
                else -> {
                    enter(Stage.LM, now)
                    codesPhase = true
                    units((metaTokens + step).toDouble(), now)
                }
            }
            "dit" -> if (total > 0 && step >= total) enter(Stage.VAE, now) else {
                enter(Stage.DIT, now)
                units(step.toDouble(), now)
            }
            "vae" -> {
                enter(Stage.VAE, now)
                if (total > 0) units(step.toDouble() / total, now)
            }
        }
    }

    /** Zamyka ostatni etap i zapamiętuje jego tempo. Tylko po udanej pracy. */
    fun finish(now: Long) = close(now)

    private fun enter(stage: Stage, now: Long) {
        if (stage.ordinal <= current.ordinal || stage !in plan.stages) return
        close(now)
        current = stage
        runs[stage] = Run(now)
    }

    private fun units(done: Double, now: Long) {
        val run = runs.getValue(current)
        if (run.firstAt < 0) {
            run.firstUnits = done
            run.firstAt = now
        }
        if (done >= run.units) {
            run.units = done
            run.unitsAt = now
        }
    }

    private fun close(now: Long) {
        val run = runs.getValue(current)
        if (run.endMs >= 0) return
        run.endMs = now
        if (current == Stage.LOAD) {
            timings.learn("$backendKey.load$temperature", (now - run.startMs).toDouble())
            return
        }
        if (run.firstAt < 0) return
        // Ostatnia jednostka kończy się razem z etapem, nie ze swoim zgłoszeniem.
        val total = when (current) {
            Stage.LM -> run.units
            Stage.DIT -> plan.steps.toDouble()
            else -> 1.0
        }
        val n = total - run.firstUnits
        val end = if (current == Stage.LM) run.unitsAt else now
        if (n <= 0 || end <= run.firstAt) return
        timings.learn(key(current, "start$temperature"), (run.firstAt - run.startMs).toDouble())
        timings.learn(key(current, "unit"), (end - run.firstAt) / n / scale(current))
        if (current == Stage.LM && (plan.textOnly || metaTokens > 0)) {
            timings.learn("$lmKey.tokens", if (plan.textOnly) run.units / textSize() else metaTokens.toDouble())
        }
    }

    private fun key(stage: Stage, what: String) = when (stage) {
        Stage.LOAD -> "$backendKey.load"
        Stage.LM -> "$backendKey.lm.${plan.composer.name}.$what"
        Stage.DIT -> "$backendKey.dit.${plan.synth.name}.$what"
        Stage.VAE -> "$backendKey.vae.$what"
    }

    /** Koszt jednostki rośnie z długością utworu; to, co zapamiętujemy, ma od niej nie zależeć. */
    private fun scale(stage: Stage) = when (stage) {
        Stage.DIT -> plan.audioSeconds + 10.0
        Stage.VAE -> plan.audioSeconds.toDouble().coerceAtLeast(1.0)
        else -> 1.0
    }

    private fun textSize() = 300.0 + plan.lyricsLength / 3.0

    private fun priorStart(stage: Stage) = if (plan.warm) {
        timings[if (stage == Stage.LOAD) "$backendKey.load$temperature" else key(stage, "start$temperature"), 500.0]
    } else when (stage) {
        Stage.LOAD -> timings["$backendKey.load", 1500.0]
        Stage.LM -> timings[key(stage, "start"), when (plan.composer) { Composer.SMALL -> 2500.0; Composer.MEDIUM -> 5000.0; Composer.LARGE -> 9000.0 }]
        Stage.DIT -> timings[key(stage, "start"), if (plan.synth == Synth.TURBO) 6000.0 else 9000.0]
        Stage.VAE -> timings[key(stage, "start"), 1500.0]
    }

    /** Wartości na pierwszy raz, zanim telefon zmierzy własne. */
    private fun priorUnit(stage: Stage): Double = scale(stage) * when (stage) {
        Stage.LOAD -> 0.0
        Stage.LM -> timings[key(stage, "unit"), slow * when (plan.composer) { Composer.SMALL -> 25.0; Composer.MEDIUM -> 55.0; Composer.LARGE -> 120.0 }]
        Stage.DIT -> timings[key(stage, "unit"), slow * when (plan.synth) { Synth.TURBO -> 8.0; Synth.XL_TURBO -> 20.0; Synth.XL_SFT -> 40.0 }]
        Stage.VAE -> timings[key(stage, "unit"), slow * 300.0]
    }

    private fun totalUnits(stage: Stage): Double = when (stage) {
        Stage.LOAD -> 0.0
        Stage.LM -> {
            val done = runs[Stage.LM]?.units ?: 0.0
            if (plan.textOnly) {
                // Długości tekstu nie znamy; gdy przekroczy szacunek, przesuwamy koniec.
                maxOf(timings["$lmKey.tokens", 1.0] * textSize(), done * 1.15)
            } else {
                val expected = if (plan.fillsMetadata) timings["$lmKey.tokens", 300.0] else 0.0
                val meta = if (codesPhase) metaTokens.toDouble() else maxOf(expected, done * 1.15)
                maxOf(meta + plan.audioSeconds * 5.0, done + 1)
            }
        }
        Stage.DIT -> plan.steps.toDouble()
        Stage.VAE -> 1.0
    }

    /** Ile własnych jednostek waży tyle samo co historia. */
    private fun patience(stage: Stage) = when (stage) {
        Stage.LM -> 40.0
        Stage.DIT -> 1.0
        else -> 0.15
    }

    fun snapshot(now: Long): JobProgress {
        val stages = plan.stages.map { stage ->
            val run = runs[stage]
            when {
                run == null -> StageProgress(stage, 0, (priorStart(stage) + totalUnits(stage) * priorUnit(stage)).toLong(), false)
                run.endMs >= 0 -> StageProgress(stage, run.endMs - run.startMs, 0, true)
                else -> StageProgress(stage, (now - run.startMs).coerceAtLeast(1), remaining(stage, run, now), false)
            }
        }
        val elapsed = now - startMs
        val left = stages.sumOf { it.remainingMs }
        bestFraction = maxOf(bestFraction, (elapsed.toFloat() / (elapsed + left).coerceAtLeast(1)).coerceAtMost(0.99f))
        return JobProgress(stages, elapsed, left, bestFraction)
    }

    private fun remaining(stage: Stage, run: Run, now: Long): Long {
        val total = totalUnits(stage)
        val prior = priorUnit(stage)
        if (run.firstAt < 0) {
            return ((priorStart(stage) - (now - run.startMs)).coerceAtLeast(0.0) + total * prior).toLong()
        }
        val n = run.units - run.firstUnits
        val measured = if (n > 0) (run.unitsAt - run.firstAt) / n else prior
        val weight = n / (n + patience(stage))
        val rate = weight * measured + (1 - weight) * prior
        return ((total - run.units) * rate - (now - run.unitsAt)).coerceAtLeast(0.0).toLong()
    }
}
