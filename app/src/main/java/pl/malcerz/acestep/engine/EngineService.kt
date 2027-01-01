package pl.malcerz.acestep.engine

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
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
import java.io.File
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
    private var busy = false
    private var lastProgress: Bundle? = null

    /** Uchwyt jest używany przez cancel() z wątku głównego w trakcie generate(). */
    private val handleLock = Any()
    private var handle = 0L
    private var loadedConfig = ""
    private var currentBackendName = ""

    @Volatile
    private var cancelRequested = false

    override fun onCreate() {
        super.onCreate()
        Notifications.createChannels(this)
        // Zmienne muszą być ustawione, zanim ggml wczyta moduły.
        Os.setenv("GGML_OPENCL_CACHE_DIR", cacheDir.path, true)
        Os.setenv("HOME", cacheDir.path, true)
        val log = logFile(this).apply { parentFile?.mkdirs() }
        NativeEngine.redirectLogs(log.path.encodeToByteArray())
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AceStep:generate")
    }

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ServiceCompat.startForeground(
            this, Notifications.ENGINE_ID, notification("Przygotowanie…", 0, 0),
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
                lastProgress?.let { send(Msg.PROGRESS, it) }
            }
            Msg.START -> if (!busy) start(GenerationRequest.from(msg.data))
            Msg.CANCEL -> {
                cancelRequested = true
                synchronized(handleLock) { if (handle != 0L) NativeEngine.cancel(handle) }
            }
            else -> return false
        }
        return true
    }

    private fun start(request: GenerationRequest) {
        busy = true
        cancelRequested = false
        report("load", 0, 0)
        wakeLock.acquire(WAKE_LOCK_MS)
        worker.execute {
            val outcome = runCatching { generate(request) }
            main.post { finish(outcome) }
        }
    }

    private fun finish(outcome: Result<Song?>) {
        busy = false
        lastProgress = null
        if (wakeLock.isHeld) wakeLock.release()
        outcome.fold(
            onSuccess = { song ->
                if (song == null) {
                    send(Msg.CANCELLED, Bundle())
                } else {
                    send(Msg.DONE, Bundle().apply { putString("id", song.id) })
                    notifyDone(song)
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

    private fun generate(r: GenerationRequest): Song? {
        val monitor = RamMonitor()
        try {
            return generate(r, monitor)
        } finally {
            val ram = monitor.stop()
            runCatching {
                logFile(this).appendText(
                    "[app] RAM telefonu: start ${ram.startBytes shr 20} MB, szczyt ${ram.peakBytes shr 20} MB " +
                        "z ${ram.totalBytes shr 20} MB (przyrost ${ram.growthBytes shr 20} MB)\n",
                )
            }
        }
    }

    /** Mierzy też wtedy, gdy interfejs jest zamknięty. */
    private inner class RamMonitor {
        @Volatile
        var peak = RamPeak.from(Ram.read(this@EngineService))
            private set
        private val thread = Thread({
            try {
                while (true) {
                    Thread.sleep(500)
                    peak = peak.with(Ram.read(this@EngineService))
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

    private fun generate(r: GenerationRequest, monitor: RamMonitor): Song? {
        val started = SystemClock.elapsedRealtime()
        val engine = prepareEngine(r)
        if (cancelRequested) return null

        val songs = SongStore(this)
        val id = songs.newId()
        val partial = File(songs.dir, "$id.part")
        try {
            val fields = NativeEngine.generate(
                engine,
                r.caption.encodeToByteArray(), r.lyrics.encodeToByteArray(),
                r.language.encodeToByteArray(), r.keyscale.encodeToByteArray(),
                r.durationSeconds.toFloat(), r.bpm, r.seed, r.simpleMode,
                partial.path.encodeToByteArray(),
                object : NativeEngine.Listener {
                    override fun onProgress(stage: String, step: Int, total: Int) {
                        main.post { if (busy) report(stage, step, total) }
                    }
                },
            )?.map { it.decodeToString() } ?: return null

            val numbers = fields[4].split('|')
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
                models = (if (r.xlDit) "DiT XL" else "DiT") + ", kompozytor " + (if (r.largeLm) "1.7B" else "0.6B"),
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
        val config = "${r.backend}/${r.largeLm}/${r.xlDit}/${r.keepLoaded}"
        if (handle != 0L && config == loadedConfig) return handle
        synchronized(handleLock) {
            if (handle != 0L) NativeEngine.destroy(handle)
            handle = 0L
        }
        if (r.keepLoaded) Os.setenv("ACESTEP_KEEP_STAGES", "1", true) else Os.unsetenv("ACESTEP_KEEP_STAGES")

        val models = ModelStore(this)
        fun path(spec: ModelStore.Spec) = models.file(spec).path.encodeToByteArray()
        val created = NativeEngine.create(
            path(ModelStore.TEXT_ENCODER),
            path(if (r.largeLm) ModelStore.LM_LARGE else ModelStore.LM_SMALL),
            path(if (r.xlDit) ModelStore.DIT_XL else ModelStore.DIT),
            path(ModelStore.VAE),
            applicationInfo.nativeLibraryDir.encodeToByteArray(),
            r.backend.id.encodeToByteArray(),
            CPU_THREADS,
        )
        synchronized(handleLock) { handle = created }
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

    private fun report(stage: String, step: Int, total: Int) {
        val data = Bundle().apply {
            putString("stage", stage)
            putInt("step", step)
            putInt("total", total)
        }
        lastProgress = data
        send(Msg.PROGRESS, data)
        notify(Notifications.ENGINE_ID, notification(stageLabel(stage), step, total))
    }

    private fun send(what: Int, data: Bundle) {
        try {
            client?.send(Message.obtain(null, what).apply { this.data = data })
        } catch (_: RemoteException) {
            client = null
        }
    }

    private fun openApp() = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
    )

    private fun notification(text: String, step: Int, total: Int): Notification =
        NotificationCompat.Builder(this, Notifications.WORK)
            .setSmallIcon(R.drawable.ic_note)
            .setContentTitle("Generowanie muzyki")
            .setContentText(text)
            .setProgress(total, step, total <= 0)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openApp())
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
        private const val WAKE_LOCK_MS = 60 * 60 * 1000L

        fun logFile(context: android.content.Context) = File(context.filesDir, "logs/engine.log")

        fun stageLabel(stage: String) = when (stage) {
            "load" -> "Uruchamianie silnika"
            "lm" -> "Kompozycja"
            "dit" -> "Synteza brzmienia"
            "vae" -> "Renderowanie dźwięku"
            else -> "Przetwarzanie"
        }
    }
}
