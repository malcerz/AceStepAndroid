package pl.malcerz.acestep.engine

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.PowerManager
import android.os.Process
import android.os.RemoteException
import android.os.SystemClock
import android.system.Os
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import pl.malcerz.acestep.MainActivity
import pl.malcerz.acestep.Notifications
import pl.malcerz.acestep.R
import pl.malcerz.acestep.data.ModelStore
import pl.malcerz.acestep.data.Ram
import pl.malcerz.acestep.data.RamPeak
import pl.malcerz.acestep.data.Song
import pl.malcerz.acestep.data.SongStore
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Trzyma silnik w osobnym procesie. Gotowa piosenka trafia na dysk tutaj,
 * więc przetrwa też zamknięcie interfejsu w trakcie generowania.
 */
class EngineService : Service() {
    private val main = Handler(Looper.getMainLooper(), ::handle)
    private val messenger = Messenger(main)
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var wakeLock: PowerManager.WakeLock

    // Tylko wątek główny.
    private var client: Messenger? = null

    /** Numer wiązania z REGISTER; odsyłany w każdej odpowiedzi, patrz [Msg.TOKEN]. */
    private var clientToken = 0L
    private var busy = false
    private var tracker: ProgressTracker? = null
    private var lastReportAt = 0L
    private var stallLimitMs = 0L

    /** Zgłoszenie postępu czekające na oddanie wątkowi głównemu; [at] to czas zgłoszenia, nie oddania. */
    private class Report(val stage: String, val step: Int, val total: Int, val at: Long)

    // Listener woła wątek silnika, oddawanie robi wątek główny; wspólne pola chroni ta blokada.
    private val progressLock = Any()
    private var pendingReport: Report? = null
    private var progressScheduled = false
    private var lastProgressDeliveryAt = 0L

    /**
     * Uchwyt jest używany przez cancel() z wątku głównego w trakcie generate(). Żyje do końca procesu,
     * więc nie potrzebuje blokady, na której wątek główny mógłby utknąć razem z silnikiem.
     */
    @Volatile
    private var handle = 0L
    private var loadedConfig = ""
    private var currentBackendName = ""

    @Volatile
    private var cancelRequested = false

    /** Ostatnie zgłoszenie silnika, do logu. */
    @Volatile
    private var lastReport = ""

    override fun onCreate() {
        super.onCreate()
        Notifications.createChannels(this)
        // Zmienne muszą być ustawione, zanim ggml wczyta moduły.
        Os.setenv("GGML_OPENCL_CACHE_DIR", cacheDir.path, true)
        Os.setenv("HOME", cacheDir.path, true)
        val log = logFile(this).apply { parentFile?.mkdirs() }
        // Po zawieszeniu użytkownik zwykle próbuje ponownie; log tamtej próby musi to przetrwać.
        for (i in KEPT_LOGS downTo 1) oldLog(this, i - 1).renameTo(oldLog(this, i))
        NativeEngine.redirectLogs(log.path.encodeToByteArray())
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AceStep:generate")
    }

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            if (busy) cancel() else stopSelf()
            return START_NOT_STICKY
        }
        ServiceCompat.startForeground(
            this, Notifications.ENGINE_ID, notification(tracker?.snapshot(SystemClock.elapsedRealtime())),
            if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0,
        )
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        // SIGKILL zwalnia od razu sesję DSP i pamięć modeli, bez ryzykownych destruktorów.
        Process.killProcess(Process.myPid())
    }

    private fun handle(msg: Message): Boolean {
        when (msg.what) {
            Msg.REGISTER -> {
                client = msg.replyTo
                clientToken = msg.data.getLong(Msg.TOKEN)
                send(Msg.HELLO)
                if (busy) sendProgress()
            }
            // START i CANCEL przyjmujemy tylko z bieżącego wiązania; spóźnione z poprzedniego
            // nie mogą ruszyć ani przerwać cudzego zlecenia. REGISTER zawsze idzie przed nimi.
            Msg.START -> if (!busy && msg.data.getLong(Msg.TOKEN) == clientToken) start(GenerationRequest.from(msg.data))
            Msg.CANCEL -> if (msg.data.getLong(Msg.TOKEN) == clientToken) cancel()
            else -> return false
        }
        return true
    }

    private fun start(request: GenerationRequest) {
        busy = true
        cancelRequested = false
        lastReport = "start"
        lastReportAt = SystemClock.elapsedRealtime()
        // CPU i GPU liczą jeden krok długiego utworu nawet kilka minut; NPU najwyżej kilkanaście sekund.
        stallLimitMs = if (request.backend == Backend.NPU) NPU_STALL_MS else SLOW_STALL_MS
        val t = ProgressTracker(request.plan(warm = handle != 0L), loadTimings(), lastReportAt)
        tracker = t
        // Żadne zgłoszenie poprzedniego zlecenia nie może trafić do nowego trackera.
        main.removeCallbacks(progressDelivery)
        synchronized(progressLock) {
            pendingReport = null
            progressScheduled = false
            lastProgressDeliveryAt = 0L
        }
        logLine("start: ${request.config}, ${request.durationSeconds} s, kroki ${request.steps}, ${request.expand ?: "utwór"}")
        tick.run()
        wakeLock.acquire(WAKE_LOCK_MS)
        worker.execute {
            val outcome = runCatching { generate(request) }
            main.post { finish(outcome, t) }
        }
    }

    /** Co sekundę: odlicza czas do końca i pilnuje, czy silnik w ogóle się odzywa. */
    private val tick: Runnable = object : Runnable {
        override fun run() {
            if (!busy) return
            val now = SystemClock.elapsedRealtime()
            if (now - lastReportAt > stallLimitMs) {
                val stage = tracker?.snapshot(now)?.current?.stage?.label
                return die(Msg.FAILED, "Silnik przestał odpowiadać (etap: $stage) i został zatrzymany. Spróbuj ponownie.")
            }
            sendProgress()
            main.postDelayed(this, 1000)
        }
    }

    /** Silnik sprawdza flagę tylko między krokami. Gdy utknie, zostaje zabicie procesu. */
    private fun cancel() {
        if (!busy || cancelRequested) return
        cancelRequested = true
        logLine("przerwanie, ostatnio: $lastReport")
        if (handle != 0L) NativeEngine.cancel(handle)
        main.postDelayed(graceOver, CANCEL_GRACE_MS)
    }

    private val graceOver = Runnable { if (busy) die(Msg.CANCELLED, null) }

    /** Kończy proces. Jądro zwalnia wtedy sesję NPU i całą pamięć, także gdy silnik wisi. */
    private fun die(what: Int, error: String?) {
        logLine("wymuszone zatrzymanie, ostatnio: $lastReport")
        send(what, Bundle().apply {
            putString("error", error)
            putBoolean(Msg.KILLED, true)
        })
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        Process.killProcess(Process.myPid())
    }

    /**
     * Wynik: [Song], [Composition] albo null po anulowaniu. Null bez anulowania to pusty wynik
     * silnika i idzie do UI jako błąd, nie jako ciche przerwanie.
     */
    private fun finish(outcome: Result<Any?>, tracker: ProgressTracker) {
        // Ostatnie zgłoszenie postępu ma trafić do trackera przed jego zamknięciem.
        main.removeCallbacks(progressDelivery)
        deliverPendingProgress()
        busy = false
        main.removeCallbacks(tick)
        main.removeCallbacks(graceOver)
        if (outcome.getOrNull() != null) {
            tracker.finish(SystemClock.elapsedRealtime())
            saveTimings()
        }
        logLine(
            "koniec: " + outcome.fold(
                { if (it == null) (if (cancelRequested) "przerwano" else "pusty wynik") else "gotowe" },
                { "błąd: ${it.message}" },
            ),
        )
        this.tracker = null
        if (wakeLock.isHeld) wakeLock.release()
        outcome.fold(
            onSuccess = { result ->
                when (result) {
                    is Song -> {
                        send(Msg.DONE, Bundle().apply { putString("id", result.id) })
                        notifyDone(result)
                    }
                    is Composition -> send(Msg.COMPOSED, result.toBundle())
                    else -> if (cancelRequested) send(Msg.CANCELLED)
                    else send(Msg.FAILED, Bundle().apply { putString("error", EMPTY_RESULT) })
                }
            },
            onFailure = { e ->
                send(Msg.FAILED, Bundle().apply { putString("error", readable(e)) })
            },
        )
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        // Gdy UI nadal jest podpięte (modele w pamięci), usługa żyje dalej jako zwykła usługa powiązana.
        stopSelf()
    }

    private fun generate(r: GenerationRequest): Any? {
        val monitor = RamMonitor()
        try {
            return if (r.expand != null) compose(r, r.expand) else generate(r, monitor)
        } finally {
            val ram = monitor.stop()
            logLine(
                "RAM telefonu: start ${ram.startBytes shr 20} MB, szczyt ${ram.peakBytes shr 20} MB " +
                    "z ${ram.totalBytes shr 20} MB (przyrost ${ram.growthBytes shr 20} MB)",
            )
        }
    }

    /** Mierzy też wtedy, gdy interfejs jest zamknięty. */
    private inner class RamMonitor {
        @Volatile
        var peak = RamPeak.from(Ram.read(this@EngineService))
            private set
        private val thread = Thread({
            try {
                var n = 0
                while (true) {
                    Thread.sleep(500)
                    val now = Ram.read(this@EngineService)
                    peak = peak.with(now)
                    // Ślad na wypadek zawieszenia: gdzie, przy jakiej pamięci i temperaturze.
                    if (++n % 20 == 0) {
                        val heat = getSystemService(PowerManager::class.java).currentThermalStatus
                        logLine("$lastReport, wolny RAM ${(now.totalBytes - now.usedBytes) shr 20} MB, stan cieplny $heat", sync = true)
                    }
                }
            } catch (_: InterruptedException) {
                // Koniec pomiaru.
            }
        }, "ram-monitor").apply { start() }

        fun stop(): RamPeak {
            thread.interrupt()
            return peak
        }
    }

    /**
     * Silnik zgłasza postęp co token, a wątek główny dostaje go najwyżej co [PROGRESS_THROTTLE_MS]:
     * zgłoszenia po drodze zastępuje najnowsze, a ostatnie zawsze jest oddane (odroczone oddanie
     * albo [finish]), więc koniec etapu nie ginie. Czas zgłoszenia zostaje oryginalny, bo na nim
     * stoją szacunki i wykrywanie zawieszenia.
     */
    private val listener = object : NativeEngine.Listener {
        override fun onProgress(stage: String, step: Int, total: Int) {
            val now = SystemClock.elapsedRealtime()
            lastReport = "$stage $step/$total"
            val delay = synchronized(progressLock) {
                pendingReport = Report(stage, step, total, now)
                if (progressScheduled) {
                    -1L
                } else {
                    progressScheduled = true
                    (lastProgressDeliveryAt + PROGRESS_THROTTLE_MS - now).coerceAtLeast(0L)
                }
            }
            if (delay >= 0) main.postDelayed(progressDelivery, delay)
        }
    }

    private val progressDelivery = Runnable { deliverPendingProgress() }

    /** Tylko wątek główny. */
    private fun deliverPendingProgress() {
        val report = synchronized(progressLock) {
            progressScheduled = false
            lastProgressDeliveryAt = SystemClock.elapsedRealtime()
            pendingReport.also { pendingReport = null }
        } ?: return
        lastReportAt = report.at
        tracker?.onReport(report.stage, report.step, report.total, report.at)
    }

    /**
     * Natywny null albo niekompletny wynik: po anulowaniu to zwykłe przerwanie, bez niego błąd
     * dla UI. Sama flaga rozstrzyga, bo silnik nie mówi, dlaczego nic nie zwrócił.
     */
    private fun emptyResult(): Nothing? {
        if (cancelRequested) return null
        throw IllegalStateException(EMPTY_RESULT)
    }

    private fun compose(r: GenerationRequest, target: Expand): Composition? {
        val engine = prepareEngine(r)
        if (cancelRequested) return null
        val raw = NativeEngine.compose(
            engine,
            r.caption.encodeToByteArray(), r.lyrics.encodeToByteArray(),
            r.language.encodeToByteArray(), r.keyscale.encodeToByteArray(), r.timesignature.encodeToByteArray(),
            r.durationSeconds.toFloat(), r.bpm, r.seed,
            r.sampling.temperature.toFloat(), r.sampling.topP.toFloat(), r.sampling.topK,
            target == Expand.SONG, listener,
        ) ?: return emptyResult()
        if (raw.size < 5) return emptyResult()
        val fields = raw.map { it.decodeToString() }
        val numbers = fields[4].split('|')
        if (numbers.size < 2) return emptyResult()
        val (bpm, timesignature) = numbers
        return Composition(target, unquote(fields[0]), unquote(fields[1]), fields[2], fields[3], bpm.toInt(), timesignature)
    }

    /** Model czasem bierze całość w cudzysłów; wersja komputerowa też go zdejmuje. */
    private fun unquote(raw: String): String {
        val text = raw.trim()
        val quoted = text.length >= 2 && text.first() == text.last() && text.first() in "'\""
        return if (quoted) text.substring(1, text.length - 1) else text
    }

    private fun generate(r: GenerationRequest, monitor: RamMonitor): Song? {
        val started = SystemClock.elapsedRealtime()
        val engine = prepareEngine(r)
        if (cancelRequested) return null

        val songs = SongStore(this)
        // Zostają po zabitym procesie.
        songs.dir.listFiles { f -> f.extension == "part" }?.forEach { it.delete() }
        val id = songs.newId()
        val partial = File(songs.dir, "$id.part")
        try {
            val raw = NativeEngine.generate(
                engine,
                r.caption.encodeToByteArray(), r.lyrics.encodeToByteArray(),
                r.language.encodeToByteArray(), r.keyscale.encodeToByteArray(), r.timesignature.encodeToByteArray(),
                r.audioCodes.toIntArray(), r.durationSeconds.toFloat(), r.bpm, r.seed, r.steps,
                r.sampling.temperature.toFloat(), r.sampling.topP.toFloat(), r.sampling.topK, r.sampling.cfgScale.toFloat(),
                partial.path.encodeToByteArray(), listener,
            ) ?: return emptyResult()
            if (raw.size < 6) return emptyResult()
            val fields = raw.map { it.decodeToString() }

            val numbers = fields[4].split('|')
            if (numbers.size < 4) return emptyResult()
            val song = Song(
                id = id,
                title = Song.titleFrom(r.caption),
                prompt = r.caption,
                caption = fields[0],
                lyrics = fields[1],
                keyscale = fields[2],
                language = fields[3],
                bpm = numbers[0].toInt(),
                seed = numbers[2].toLong(),
                durationSeconds = numbers[3].toInt(),
                backend = currentBackendName,
                generationSeconds = ((SystemClock.elapsedRealtime() - started) / 1000).toInt(),
                createdAt = System.currentTimeMillis(),
                models = "${r.synth.label}, kompozytor ${r.composer.label}",
                timesignature = numbers[1].toInt(),
                steps = if (r.steps > 0) r.steps else r.synth.steps,
                sampling = r.sampling,
                audioCodes = fields[5].split(',').mapNotNull(String::toIntOrNull),
                synth = r.synth,
                composer = r.composer,
                ramPeakBytes = monitor.peak.peakBytes,
                ramGrowthBytes = monitor.peak.growthBytes,
            )
            songs.save(song, partial)
            return song
        } finally {
            partial.delete()
        }
    }

    private fun prepareEngine(r: GenerationRequest): Long {
        val config = r.config
        if (handle != 0L) {
            // Zniszczenie silnika i utworzenie drugiego w tym samym procesie to ryzyko; klient startuje nowy proces.
            check(config == loadedConfig) { "Silnik ma już wczytane inne modele. Spróbuj ponownie." }
            return handle
        }
        if (r.keepLoaded) Os.setenv("ACESTEP_KEEP_STAGES", "1", true) else Os.unsetenv("ACESTEP_KEEP_STAGES")

        val models = ModelStore(this)
        fun path(spec: ModelStore.Spec) = models.file(spec).path.encodeToByteArray()
        val created = NativeEngine.create(
            path(ModelStore.TEXT_ENCODER),
            path(r.composer.spec),
            path(r.synth.spec),
            path(ModelStore.VAE),
            applicationInfo.nativeLibraryDir.encodeToByteArray(),
            r.backend.id.encodeToByteArray(),
            CPU_THREADS,
        )
        check(created != 0L) { "Silnik nie uruchomił się. Przyczyna jest w logu." }
        handle = created
        loadedConfig = config
        currentBackendName = NativeEngine.backendName(created).decodeToString()
        return created
    }

    private fun readable(e: Throwable): String {
        val raw = e.message ?: e.toString()
        return if ("backend init failed" in raw) {
            "Wybrany układ obliczeniowy nie uruchomił się na tym telefonie. Przyczyna jest w logu. " +
                "Na karcie Modele możesz przełączyć się na inny."
        } else {
            raw
        }
    }

    private fun sendProgress() {
        val progress = tracker?.snapshot(SystemClock.elapsedRealtime()) ?: return
        send(Msg.PROGRESS, progress.toBundle())
        notify(Notifications.ENGINE_ID, notification(progress))
    }

    private fun send(what: Int, data: Bundle = Bundle()) {
        data.putInt(Msg.PID, Process.myPid())
        data.putLong(Msg.TOKEN, clientToken)
        try {
            client?.send(Message.obtain(null, what).apply { this.data = data })
        } catch (_: RemoteException) {
            client = null
        }
    }

    private fun logLine(text: String, sync: Boolean = false) {
        runCatching {
            FileOutputStream(logFile(this), true).use { out ->
                val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
                out.write("[app] $time $text\n".encodeToByteArray())
                // Bez tego ostatnie pół minuty logu ginie przy resecie telefonu.
                if (sync) out.fd.sync()
            }
        }
    }

    private fun timingsFile() = File(filesDir, "timings.json")
    private var timings = Timings()
    private fun loadTimings(): Timings {
        timings = runCatching {
            val json = JSONObject(timingsFile().readText())
            Timings(json.keys().asSequence().associateWith(json::getDouble))
        }.getOrElse { Timings() }
        return timings
    }
    private fun saveTimings() {
        runCatching { timingsFile().writeText(JSONObject(timings.all()).toString()) }
    }

    private fun openApp() = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
    )

    private fun notification(p: JobProgress?): Notification =
        NotificationCompat.Builder(this, Notifications.WORK)
            .setSmallIcon(R.drawable.ic_note)
            .setContentTitle(if (cancelRequested) "Przerywanie…" else "Generowanie muzyki")
            .setContentText(p?.let { "${it.current.stage.label}, zostało ${formatDuration(it.remainingMs)}" } ?: "Przygotowanie…")
            .setProgress(100, ((p?.fraction ?: 0f) * 100).toInt(), p == null)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openApp())
            .addAction(
                0, "Przerwij",
                PendingIntent.getService(
                    this, 1, Intent(this, EngineService::class.java).setAction(ACTION_CANCEL), PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            .build()

    private fun notifyDone(song: Song) = notify(
        Notifications.DONE_ID,
        NotificationCompat.Builder(this, Notifications.DONE)
            .setSmallIcon(R.drawable.ic_note)
            .setContentTitle("Piosenka gotowa")
            .setContentText(song.title)
            .setAutoCancel(true)
            .setContentIntent(openApp())
            .build(),
    )

    private fun notify(id: Int, n: Notification) {
        try {
            NotificationManagerCompat.from(this).notify(id, n)
        } catch (_: SecurityException) {
            // Brak zgody na powiadomienia: generowanie działa bez nich.
        }
    }

    companion object {
        private const val CPU_THREADS = 6
        private const val WAKE_LOCK_MS = 3 * 60 * 60 * 1000L
        private const val CANCEL_GRACE_MS = 3000L
        // Dłużej niż limit w ggml-hexagon (60 s), bo on zostawia w logu dokładniejszy opis.
        private const val NPU_STALL_MS = 120_000L
        private const val SLOW_STALL_MS = 20 * 60_000L
        private const val ACTION_CANCEL = "pl.malcerz.acestep.CANCEL"
        private const val KEPT_LOGS = 3
        private const val PROGRESS_THROTTLE_MS = 250L
        private const val EMPTY_RESULT =
            "Silnik zakończył pracę bez wyniku i bez błędu. Szczegóły są w logu (karta Modele). Spróbuj ponownie."

        fun logFile(context: Context) = oldLog(context, 0)
        private fun oldLog(context: Context, age: Int) =
            File(context.filesDir, if (age == 0) "logs/engine.log" else "logs/engine-$age.log")

        /** Bieżący log i kilka poprzednich, od najstarszego. */
        fun logHistory(context: Context): String = (KEPT_LOGS downTo 0).map { oldLog(context, it) }.filter { it.exists() }
            .joinToString("\n") { "===== ${it.name}, ${Date(it.lastModified())} =====\n" + it.readText() }

        fun formatDuration(ms: Long): String {
            val s = (ms + 500) / 1000
            return "%d:%02d".format(s / 60, s % 60)
        }
    }
}
