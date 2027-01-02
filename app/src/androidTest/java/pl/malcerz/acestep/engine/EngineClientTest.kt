package pl.malcerz.acestep.engine

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import pl.malcerz.acestep.data.Composer
import pl.malcerz.acestep.data.LmSampling
import pl.malcerz.acestep.data.Synth
import java.io.File

/** Prawdziwa usługa i jej osobny proces, a zamiast silnika atrapa z native/stub, która umie się zawiesić. */
@RunWith(AndroidJUnit4::class)
class EngineClientTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var activity: ActivityScenario<Activity>
    private lateinit var client: EngineClient

    @Before
    fun setUp() {
        activity = ActivityScenario.launch(Intent(context, Activity::class.java))
        onMain { client = EngineClient(context) }
    }

    @After
    fun tearDown() {
        onMain { client.cancel(); client.detach() }
        activity.close()
        SystemClock.sleep(1500)
    }

    private fun <T> onMain(block: suspend () -> T): T = runBlocking { withContext(Dispatchers.Main) { block() } }

    private fun request(
        caption: String, composer: Composer = Composer.MEDIUM, keep: Boolean = false, expand: Expand? = null,
    ) = GenerationRequest(
        caption = caption, lyrics = "x", language = "pl", keyscale = "", timesignature = "", durationSeconds = 60,
        bpm = 0, seed = -1, steps = 0, sampling = LmSampling(), audioCodes = emptyList(), backend = Backend.NPU,
        composer = composer, synth = Synth.TURBO, keepLoaded = keep, expand = expand,
    )

    private fun await(timeoutMs: Long, condition: (EngineState) -> Boolean): EngineState =
        runBlocking { withTimeout(timeoutMs) { client.state.first(condition) } }

    private fun generateSuccessfully(r: GenerationRequest) {
        onMain { client.generate(r) }
        val end = await(40_000) { it !is EngineState.Running }
        assertTrue("$end", end is EngineState.Done)
        onMain { client.dismiss() }
    }

    private fun startAndReachComposer(caption: String): Int {
        onMain { client.generate(request(caption)) }
        await(20_000) { it is EngineState.Running && it.progress?.current?.stage == Stage.LM && it.progress!!.elapsedMs > 3500 }
        return client.enginePid
    }

    /** Zwraca czas od dotknięcia Przerwij do gotowości na następne zlecenie. */
    private fun cancelAndWait(): Long {
        val t = SystemClock.elapsedRealtime()
        onMain { client.cancel() }
        assertTrue((client.state.value as? EngineState.Running)?.cancelling ?: true)
        val end = await(10_000) { it !is EngineState.Running }
        assertEquals(EngineState.Idle, end)
        return SystemClock.elapsedRealtime() - t
    }

    private fun assertGone(pid: Int) {
        assertTrue(pid > 0)
        repeat(50) { if (!File("/proc/$pid").exists()) return; SystemClock.sleep(100) }
        assertFalse("proces $pid nadal działa", File("/proc/$pid").exists())
    }

    @Test
    fun progressGrowsToTheEnd() {
        val seen = mutableListOf<JobProgress>()
        onMain { client.generate(request("ok")) }
        runBlocking {
            withTimeout(40_000) {
                client.state.first { s -> (s as? EngineState.Running)?.progress?.let { seen += it }; s !is EngineState.Running }
            }
        }
        assertTrue(client.state.value is EngineState.Done)
        assertTrue("za mało odczytów: ${seen.size}", seen.size >= 4)
        seen.zipWithNext { a, b -> assertTrue(b.fraction >= a.fraction) }
        assertEquals(Stage.entries.toList(), seen.first().stages.map { it.stage })
    }

    @Test
    fun hungEngineCanBeCancelledAndSmallerModelWorksNext() {
        val pid = startAndReachComposer("HANG")
        val took = cancelAndWait()
        assertTrue("przerwanie trwało $took ms", took < 4500)
        assertGone(pid)
        generateSuccessfully(request("ok", Composer.SMALL))
    }

    @Test
    fun hungServiceIsKilledByTheInterface() {
        val pid = startAndReachComposer("HANG_MAIN")
        val took = cancelAndWait()
        assertTrue("przerwanie trwało $took ms", took < 6500)
        assertGone(pid)
        generateSuccessfully(request("ok"))
    }

    @Test
    fun healthyEngineStopsGently() {
        onMain { client.generate(request("ok")) }
        await(20_000) { it is EngineState.Running && it.progress?.current?.stage == Stage.LM }
        assertTrue(cancelAndWait() < 2500)
    }

    @Test
    fun crashIsReportedAndNextSongWorks() {
        onMain { client.generate(request("CRASH")) }
        val end = await(30_000) { it !is EngineState.Running }
        assertEquals(EngineState.Failed(EngineClient.CRASH), end)
        generateSuccessfully(request("ok"))
    }

    @Test
    fun changingModelStartsNewProcess() {
        generateSuccessfully(request("ok", keep = true))
        val first = client.enginePid
        generateSuccessfully(request("ok", keep = true))
        assertEquals("te same modele, ten sam proces", first, client.enginePid)
        generateSuccessfully(request("ok", Composer.SMALL, keep = true))
        assertNotEquals(first, client.enginePid)
        assertGone(first)
    }

    @Test
    fun cancelRightAfterStart() {
        onMain { client.generate(request("ok")); client.cancel() }
        await(10_000) { it is EngineState.Idle }
        generateSuccessfully(request("ok"))
    }

    /** Atrapa ma compose, więc rozszerzanie opisu działa też na emulatorze. */
    @Test
    fun composeReturnsResult() {
        onMain { client.generate(request("ok", expand = Expand.CAPTION)) }
        val end = await(20_000) { it !is EngineState.Running }
        assertTrue("$end", end is EngineState.Composed)
        val result = (end as EngineState.Composed).result
        assertEquals(Expand.CAPTION, result.target)
        assertEquals("ok", result.caption)
        assertEquals(120, result.bpm)
        onMain { client.dismiss() }
    }

    /** Pusty wynik silnika bez anulowania to błąd dla UI, nie ciche Idle. */
    @Test
    fun emptyResultIsFailureNotIdle() {
        onMain { client.generate(request("EMPTY")) }
        val end = await(20_000) { it !is EngineState.Running }
        assertTrue("$end", end is EngineState.Failed)
        assertTrue((end as EngineState.Failed).message.contains("bez wyniku"))
        generateSuccessfully(request("ok"))
    }

    /** Cancel w trakcie oczekiwania na śmierć ciepłego procesu zabija go, nie zostawia w RAM. */
    @Test
    fun cancelWhileChangingModelKillsWarmProcess() {
        generateSuccessfully(request("ok", keep = true))
        val warm = client.enginePid
        onMain { client.generate(request("ok", Composer.SMALL, keep = true)); client.cancel() }
        await(10_000) { it is EngineState.Idle }
        assertGone(warm)
        generateSuccessfully(request("ok"))
    }

    /** Detach nie zostawia Running na zawsze, a attach odtwarza je z trwającego generowania. */
    @Test
    fun detachResetsRunningAndAttachRestoresIt() {
        onMain { client.generate(request("ok")) }
        await(20_000) { it is EngineState.Running && it.progress != null }
        onMain { client.detach() }
        assertEquals(EngineState.Idle, client.state.value)
        onMain { client.attachIfRunning() }
        await(10_000) { it is EngineState.Running && it.progress != null }
        cancelAndWait()
    }
}
