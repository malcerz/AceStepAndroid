package pl.malcerz.acestep.data

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pl.malcerz.acestep.MainActivity
import pl.malcerz.acestep.Notifications
import pl.malcerz.acestep.R
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.coroutineContext

sealed interface DownloadState {
    data object Idle : DownloadState
    data class Running(val label: String, val doneBytes: Long, val totalBytes: Long, val verifying: Boolean) : DownloadState
    data class Failed(val message: String) : DownloadState
}

/** Przenosi modele z wersji 0.1.0, pobiera brakujące z wznawianiem i sprawdza SHA-256. */
class DownloadService : Service() {
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ServiceCompat.startForeground(
            this, Notifications.DOWNLOAD_ID, notification("Łączenie…", 0, 0), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
        if (job?.isActive == true) return START_NOT_STICKY
        // Albo komplet modeli muzycznych (composer+synth), albo jeden model asystenta
        // opisany wprost w extrasach; pobieranie zawsze tylko na żądanie użytkownika.
        val assistantSpec = try {
            assistantSpecFrom(intent)
        } catch (e: IllegalArgumentException) {
            _state.value = DownloadState.Failed("Zła specyfikacja modelu asystenta: ${e.message}")
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val composer = Composer.valueOf(intent?.getStringExtra(EXTRA_COMPOSER) ?: Composer.MEDIUM.name)
        val synth = Synth.valueOf(intent?.getStringExtra(EXTRA_SYNTH) ?: Synth.TURBO.name)
        // Poprzedni egzemplarz usługi mógł jeszcze kończyć zapis do .part po stop();
        // nowe pobieranie czeka na jego job, żeby dwóch piszących nie mieszało pliku.
        val previous = lastJob
        if (!scope.isActive) scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val started = scope.launch {
            previous?.join()
            val lock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AceStep:download")
            lock.acquire(6 * 60 * 60 * 1000L)
            try {
                withContext(Dispatchers.IO) {
                    if (assistantSpec != null) downloadSpecs(listOf(assistantSpec), moveLegacy = false)
                    else downloadSpecs(ModelStore.required(composer, synth), moveLegacy = true)
                }
                if (lastJob === coroutineContext[Job]) _state.value = DownloadState.Idle
            } catch (e: CancellationException) {
                if (lastJob === coroutineContext[Job]) _state.value = DownloadState.Idle
                throw e
            } catch (e: Exception) {
                if (lastJob === coroutineContext[Job]) {
                    _state.value = DownloadState.Failed(e.message ?: e.toString())
                }
            } finally {
                if (lock.isHeld) lock.release()
                // Tylko własny startId: starszy job nie gasi usługi wznowionej po stop().
                stopSelf(startId)
            }
        }
        job = started
        lastJob = started
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        // Gdy nowsze pobieranie już czeka w kolejce, jego stan Running ma zostać.
        if (lastJob === job) {
            _state.value.let { if (it is DownloadState.Running) _state.value = DownloadState.Idle }
        }
        super.onDestroy()
    }

    /** Android 15+: limit 6 h dla dataSync. Pobrana część zostaje i da się wznowić. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        _state.value = DownloadState.Failed("System przerwał długie pobieranie. Wznów je, zacznie od miejsca przerwania.")
        job?.cancel()
        stopSelf()
    }

    /**
     * Pobiera brakujące z [specs] z wznawianiem i weryfikacją SHA-256. [moveLegacy]
     * tylko dla modeli muzycznych: przenosi pliki z prywatnego folderu wersji 0.1.0.
     */
    private suspend fun downloadSpecs(specs: List<ModelStore.Spec>, moveLegacy: Boolean) {
        val store = ModelStore(this)
        if (!store.hasAccess()) throw IOException("Brak dostępu do plików. Zezwól na niego na karcie Modele.")
        for (spec in specs) {
            val dir = store.dirFor(spec)
            if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Nie można utworzyć folderu ${spec.folder}.")
        }
        // Pliki już na miejscu, ale bez znacznika weryfikacji (ręcznie wgrane, sprzed
        // aktualizacji aplikacji, podmienione): suma decyduje, czy zostają, czy pobieramy od nowa.
        for (spec in specs) {
            if (store.isPresent(spec) && !store.isReady(spec)) {
                publish(spec.label, 0, spec.bytes, true)
                if (!store.verify(spec)) store.file(spec).delete()
            }
        }
        // Najpierw przenoszenie: każde zwalnia tyle, ile zajęło, zanim zacznie się pobieranie.
        val moved = if (moveLegacy) ModelStore.ALL.filter(store::isLegacy) else emptyList()
        val missing = moved + specs.filterNot(store::isReady).filterNot { it in moved }
        val total = missing.sumOf { it.bytes }
        val download = missing.filterNot { it in moved }
        missing.forEach { if (ModelStore.isSymlink(store.partial(it))) store.partial(it).delete() }
        val needed = (moved.maxOfOrNull { it.bytes } ?: 0L) + download.sumOf { it.bytes - store.partial(it).length() }
        // Wszystkie foldery modeli leżą w tej samej pamięci telefonu.
        if (store.dirFor(specs.first()).usableSpace < needed + RESERVE_BYTES) {
            throw IOException("Za mało miejsca: potrzeba jeszcze ${formatBytes(needed + RESERVE_BYTES)}.")
        }
        var before = 0L
        for (spec in missing) {
            val part = store.partial(spec)
            // Symlink pod ścieżką .part przekierowałby zapis kilku GB w cudze miejsce.
            if (ModelStore.isSymlink(part)) part.delete()
            if (spec in moved) copy(store.legacy(spec), part) { publish("Przenoszenie: ${spec.label}", before + it, total, false) }
            var failures = 0
            while (part.length() != spec.bytes) {
                val sizeBefore = part.length()
                try {
                    fetch(spec, part) { publish(spec.label, before + it, total, false) }
                } catch (e: FatalDownloadException) {
                    throw e
                } catch (e: IOException) {
                    // Liczymy tylko próby bez postępu, więc słaby zasięg nie kończy pobierania.
                    failures = if (part.length() > sizeBefore) 1 else failures + 1
                    if (failures > MAX_FAILURES) throw IOException("Pobieranie przerwane: ${e.message}", e)
                    delay(2000L * failures)
                }
            }
            publish(spec.label, before + spec.bytes, total, true)
            if (ModelStore.sha256(part) != spec.sha256) {
                part.delete()
                store.legacy(spec).delete()
                throw IOException("${spec.label}: zła suma kontrolna. Spróbuj pobrać ponownie.")
            }
            if (ModelStore.isSymlink(store.file(spec))) store.file(spec).delete()
            if (!part.renameTo(store.file(spec))) throw IOException("Nie można zapisać ${spec.fileName}")
            store.markVerified(spec)
            store.legacy(spec).delete()
            before += spec.bytes
        }
        if (moveLegacy) store.cleanLegacy()
    }

    /** Pamięć prywatna i wspólna to różne systemy plików, więc renameTo() tu nie działa. */
    private suspend fun copy(from: File, to: File, onBytes: (Long) -> Unit) {
        var written = 0L
        from.inputStream().use { input ->
            FileOutputStream(to).use { out ->
                val buffer = ByteArray(1 shl 20)
                while (true) {
                    coroutineContext.ensureActive()
                    val n = input.read(buffer)
                    if (n < 0) break
                    // Anulowanie mogło przyjść podczas blokującego odczytu; po nim nie piszemy,
                    // bo wznowione pobieranie może już pisać do tego samego pliku.
                    coroutineContext.ensureActive()
                    out.write(buffer, 0, n)
                    written += n
                    onBytes(written)
                }
                out.fd.sync()
            }
        }
    }

    private suspend fun fetch(spec: ModelStore.Spec, part: File, onBytes: (Long) -> Unit) {
        if (ModelStore.isSymlink(part) || part.length() > spec.bytes) part.delete()
        val offset = part.length()
        val connection = URL(spec.url).openConnection() as HttpURLConnection
        connection.connectTimeout = 20_000
        connection.readTimeout = 30_000
        connection.setRequestProperty("Accept-Encoding", "identity")
        if (offset > 0) connection.setRequestProperty("Range", "bytes=$offset-")
        try {
            val code = connection.responseCode
            if (code != 200 && code != 206) throw IOException("serwer odpowiedział kodem $code")
            val append = offset > 0 && code == 206
            if (append) {
                // 206 bez zgodnego Content-Range mógłby dokleić dane od złego miejsca.
                val rangeStart = parseContentRangeStart(connection.getHeaderField("Content-Range"))
                if (rangeStart != offset) {
                    part.delete()
                    throw IOException("serwer wznowił pobieranie od złego miejsca")
                }
            }
            var written = if (append) offset else 0L
            val expected = spec.bytes - written
            val declared = connection.contentLengthLong
            if (declared > expected) {
                throw FatalDownloadException(
                    "${spec.label}: serwer wysyła więcej danych, niż ma model. Pobieranie przerwane.",
                )
            }
            FileOutputStream(part, append).use { out ->
                connection.inputStream.use { input ->
                    val buffer = ByteArray(1 shl 18)
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        // Jak w copy(): po anulowaniu podczas odczytu nie dopisujemy do .part.
                        coroutineContext.ensureActive()
                        if (written + n > spec.bytes) {
                            throw FatalDownloadException(
                                "${spec.label}: serwer wysyła więcej danych, niż ma model. Pobieranie przerwane.",
                            )
                        }
                        out.write(buffer, 0, n)
                        written += n
                        onBytes(written)
                    }
                }
            }
            if (written < spec.bytes) throw IOException("połączenie zerwane")
        } finally {
            connection.disconnect()
        }
    }

    private var lastPublish = 0L

    private fun publish(label: String, done: Long, total: Long, verifying: Boolean) {
        val now = System.currentTimeMillis()
        if (!verifying && now - lastPublish < 500) return
        lastPublish = now
        _state.value = DownloadState.Running(label, done, total, verifying)
        try {
            val text = if (verifying) "Sprawdzanie: $label" else "$label, ${formatBytes(done)} z ${formatBytes(total)}"
            NotificationManagerCompat.from(this)
                .notify(Notifications.DOWNLOAD_ID, notification(text, (done * 100 / total).toInt(), 100))
        } catch (_: SecurityException) {
            // Brak zgody na powiadomienia.
        }
    }

    private fun notification(text: String, step: Int, total: Int): Notification {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, Notifications.WORK)
            .setSmallIcon(R.drawable.ic_note)
            .setContentTitle("Pobieranie modeli")
            .setContentText(text)
            .setContentIntent(open)
            .setProgress(total, step, total == 0)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }

    /** Specyfikacja modelu asystenta z extrasów; null = pobieranie modeli muzycznych. */
    private fun assistantSpecFrom(intent: Intent?): ModelStore.Spec? {
        val fileName = intent?.getStringExtra(EXTRA_FILE) ?: return null
        val folder = intent.getStringExtra(EXTRA_FOLDER) ?: return null
        val url = intent.getStringExtra(EXTRA_URL) ?: return null
        val sha256 = intent.getStringExtra(EXTRA_SHA256) ?: return null
        val bytes = intent.getLongExtra(EXTRA_BYTES, 0L)
        // Usługa nie jest eksportowana, ale specyfikacja z extrasów nie może wskazać
        // zapisu poza folderami modeli ani pobrania spoza HTTPS.
        require(folder == ModelStore.FOLDER || folder == ModelStore.LLM_FOLDER) { "zły folder modelu" }
        require(url.startsWith("https://")) { "zły adres modelu" }
        require(bytes > 0 && sha256.length == 64 && '/' !in fileName && ".." !in fileName) { "zła specyfikacja modelu" }
        return ModelStore.Spec(
            fileName, intent.getStringExtra(EXTRA_LABEL) ?: fileName, bytes, sha256, folder, url,
        )
    }

    companion object {
        private const val EXTRA_COMPOSER = "composer"
        private const val EXTRA_SYNTH = "synth"
        private const val EXTRA_FILE = "assistantFile"
        private const val EXTRA_LABEL = "assistantLabel"
        private const val EXTRA_BYTES = "assistantBytes"
        private const val EXTRA_SHA256 = "assistantSha256"
        private const val EXTRA_FOLDER = "assistantFolder"
        private const val EXTRA_URL = "assistantUrl"
        private const val MAX_FAILURES = 5
        private const val RESERVE_BYTES = 500_000_000L

        private val _state = MutableStateFlow<DownloadState>(DownloadState.Idle)
        val state: StateFlow<DownloadState> = _state

        /** Job ostatniego pobierania, także po zniszczeniu egzemplarza usługi. */
        @Volatile
        private var lastJob: Job? = null

        fun start(context: Context, composer: Composer, synth: Synth) {
            _state.value = DownloadState.Running("Łączenie", 0, 0, false)
            ContextCompat.startForegroundService(
                context, Intent(context, DownloadService::class.java)
                    .putExtra(EXTRA_COMPOSER, composer.name).putExtra(EXTRA_SYNTH, synth.name),
            )
        }

        /** Jeden model asystenta (Modele/LLM). Bez autopobierania: woła tylko UI po zgodzie. */
        fun startAssistant(context: Context, spec: ModelStore.Spec) {
            _state.value = DownloadState.Running("Łączenie", 0, 0, false)
            ContextCompat.startForegroundService(
                context, Intent(context, DownloadService::class.java)
                    .putExtra(EXTRA_FILE, spec.fileName)
                    .putExtra(EXTRA_LABEL, spec.label)
                    .putExtra(EXTRA_BYTES, spec.bytes)
                    .putExtra(EXTRA_SHA256, spec.sha256)
                    .putExtra(EXTRA_FOLDER, spec.folder)
                    .putExtra(EXTRA_URL, spec.url),
            )
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, DownloadService::class.java))
        }
    }
}

/** Błąd, którego ponowienie nie naprawi (np. serwer wysyła inną treść niż model). */
private class FatalDownloadException(message: String) : IOException(message)

/** Początek zakresu z nagłówka "Content-Range: bytes 123-456/789", null gdy brak lub zły. */
internal fun parseContentRangeStart(header: String?): Long? {
    val range = header?.trim()?.removePrefix("bytes ") ?: return null
    return range.substringBefore('-').trim().toLongOrNull()
}

fun formatBytes(bytes: Long): String =
    if (bytes >= 1_000_000_000) "%.1f GB".format(bytes / 1e9) else "%.0f MB".format(bytes / 1e6)
