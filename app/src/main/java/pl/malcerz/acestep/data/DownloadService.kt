package pl.malcerz.acestep.data

import android.app.Notification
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pl.malcerz.acestep.Notifications
import pl.malcerz.acestep.R
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

sealed interface DownloadState {
    data object Idle : DownloadState
    data class Running(val label: String, val doneBytes: Long, val totalBytes: Long, val verifying: Boolean) : DownloadState
    data class Failed(val message: String) : DownloadState
}

/** Przenosi modele z wersji 0.1.0, pobiera brakujące z wznawianiem i sprawdza SHA-256. */
class DownloadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ServiceCompat.startForeground(
            this, Notifications.DOWNLOAD_ID, notification("Łączenie…", 0, 0), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
        if (job?.isActive == true) return START_NOT_STICKY
        val composer = Composer.valueOf(intent?.getStringExtra(EXTRA_COMPOSER) ?: Composer.MEDIUM.name)
        val synth = Synth.valueOf(intent?.getStringExtra(EXTRA_SYNTH) ?: Synth.TURBO.name)
        job = scope.launch {
            val lock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AceStep:download")
            lock.acquire(6 * 60 * 60 * 1000L)
            try {
                withContext(Dispatchers.IO) { downloadAll(composer, synth) }
                _state.value = DownloadState.Idle
            } catch (e: CancellationException) {
                _state.value = DownloadState.Idle
                throw e
            } catch (e: Exception) {
                _state.value = DownloadState.Failed(e.message ?: e.toString())
            } finally {
                if (lock.isHeld) lock.release()
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        _state.value.let { if (it is DownloadState.Running) _state.value = DownloadState.Idle }
        super.onDestroy()
    }

    /** Android 15+: limit 6 h dla dataSync. Pobrana część zostaje i da się wznowić. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        _state.value = DownloadState.Failed("System przerwał długie pobieranie. Wznów je, zacznie od miejsca przerwania.")
        job?.cancel()
        stopSelf()
    }

    private suspend fun downloadAll(composer: Composer, synth: Synth) {
        val store = ModelStore(this)
        if (!store.hasAccess()) throw IOException("Brak dostępu do plików. Zezwól na niego na karcie Modele.")
        if (!store.dir.isDirectory && !store.dir.mkdirs()) throw IOException("Nie można utworzyć folderu ${ModelStore.FOLDER}.")
        // Najpierw przenoszenie: każde zwalnia tyle, ile zajęło, zanim zacznie się pobieranie.
        val moved = ModelStore.ALL.filter(store::isLegacy)
        val missing = moved + store.missing(composer, synth).filterNot { it in moved }
        val total = missing.sumOf { it.bytes }
        val download = missing.filterNot { it in moved }
        val needed = (moved.maxOfOrNull { it.bytes } ?: 0L) + download.sumOf { it.bytes - store.partial(it).length() }
        if (store.dir.usableSpace < needed + RESERVE_BYTES) {
            throw IOException("Za mało miejsca: potrzeba jeszcze ${formatBytes(needed + RESERVE_BYTES)}.")
        }
        var before = 0L
        for (spec in missing) {
            val part = store.partial(spec)
            if (spec in moved) copy(store.legacy(spec), part) { publish("Przenoszenie: ${spec.label}", before + it, total, false) }
            var failures = 0
            while (part.length() != spec.bytes) {
                val sizeBefore = part.length()
                try {
                    fetch(spec, part) { publish(spec.label, before + it, total, false) }
                } catch (e: IOException) {
                    // Liczymy tylko próby bez postępu, więc słaby zasięg nie kończy pobierania.
                    failures = if (part.length() > sizeBefore) 1 else failures + 1
                    if (failures > MAX_FAILURES) throw IOException("Pobieranie przerwane: ${e.message}", e)
                    delay(2000L * failures)
                }
            }
            publish(spec.label, before + spec.bytes, total, true)
            if (sha256(part) != spec.sha256) {
                part.delete()
                store.legacy(spec).delete()
                throw IOException("${spec.label}: zła suma kontrolna. Spróbuj pobrać ponownie.")
            }
            if (!part.renameTo(store.file(spec))) throw IOException("Nie można zapisać ${spec.fileName}")
            store.legacy(spec).delete()
            before += spec.bytes
        }
        store.cleanLegacy()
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
                    out.write(buffer, 0, n)
                    written += n
                    onBytes(written)
                }
                out.fd.sync()
            }
        }
    }

    private suspend fun fetch(spec: ModelStore.Spec, part: File, onBytes: (Long) -> Unit) {
        if (part.length() > spec.bytes) part.delete()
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
            var written = if (append) offset else 0L
            FileOutputStream(part, append).use { out ->
                connection.inputStream.use { input ->
                    val buffer = ByteArray(1 shl 18)
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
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

    private suspend fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1 shl 20)
            while (true) {
                coroutineContext.ensureActive()
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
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

    private fun notification(text: String, step: Int, total: Int): Notification =
        NotificationCompat.Builder(this, Notifications.WORK)
            .setSmallIcon(R.drawable.ic_note)
            .setContentTitle("Pobieranie modeli")
            .setContentText(text)
            .setProgress(total, step, total == 0)
            .setOngoing(true)
            .setSilent(true)
            .build()

    companion object {
        private const val EXTRA_COMPOSER = "composer"
        private const val EXTRA_SYNTH = "synth"
        private const val MAX_FAILURES = 5
        private const val RESERVE_BYTES = 500_000_000L

        private val _state = MutableStateFlow<DownloadState>(DownloadState.Idle)
        val state: StateFlow<DownloadState> = _state

        fun start(context: Context, composer: Composer, synth: Synth) {
            _state.value = DownloadState.Running("Łączenie", 0, 0, false)
            ContextCompat.startForegroundService(
                context, Intent(context, DownloadService::class.java)
                    .putExtra(EXTRA_COMPOSER, composer.name).putExtra(EXTRA_SYNTH, synth.name),
            )
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, DownloadService::class.java))
        }

        fun dismissError() {
            if (_state.value is DownloadState.Failed) _state.value = DownloadState.Idle
        }
    }
}

fun formatBytes(bytes: Long): String =
    if (bytes >= 1_000_000_000) "%.1f GB".format(bytes / 1e9) else "%.0f MB".format(bytes / 1e6)
