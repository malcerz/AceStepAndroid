package pl.malcerz.acestep.data

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.coroutineContext

data class Update(val version: String, val url: String, val bytes: Long, val sha256: String)

sealed interface UpdateState {
    data object None : UpdateState
    data class Available(val update: Update, val error: String? = null) : UpdateState
    data class Downloading(val update: Update, val doneBytes: Long) : UpdateState
    data class Installing(val update: Update) : UpdateState
}

/** Sprawdza najnowsze wydanie na GitHubie i instaluje je. Obcy podpis odrzuca sam Android. */
object Updater {
    private const val LATEST = "https://api.github.com/repos/malcerz/AceStepAndroid/releases/latest"
    private const val CHECK_INTERVAL_MS = 60 * 60 * 1000L

    private val _state = MutableStateFlow<UpdateState>(UpdateState.None)
    val state: StateFlow<UpdateState> = _state

    private var lastCheck = 0L

    /** Chroni przejścia stanu między check() a install() przed wyścigiem wątków. */
    private val stateLock = Any()

    /** Trwa pobieranie/instalacja; drugie install() i nadpisanie stanu przez check() są zablokowane. */
    private var installing = false

    fun installedVersion(context: Context): String =
        context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()

    /** Zwraca false, jeśli nowszej wersji nie ma. Bez [force] pyta najwyżej raz na godzinę. */
    suspend fun check(context: Context, force: Boolean): Boolean {
        val current = _state.value
        if (current is UpdateState.Downloading || current is UpdateState.Installing) return true
        val now = SystemClock.elapsedRealtime()
        if (!force && lastCheck != 0L && now - lastCheck < CHECK_INTERVAL_MS) return current is UpdateState.Available
        val latest = withContext(Dispatchers.IO) { fetchLatest() }
        lastCheck = now
        val newer = latest?.takeIf { isNewer(it.version, installedVersion(context)) }
        synchronized(stateLock) {
            // Instalacja mogła ruszyć, gdy check() czekało na sieć; jej stanu nie nadpisujemy.
            val s = _state.value
            if (installing || s is UpdateState.Downloading || s is UpdateState.Installing) return true
            _state.value = if (newer != null) UpdateState.Available(newer) else UpdateState.None
        }
        return newer != null
    }

    suspend fun install(context: Context) {
        val update = synchronized(stateLock) {
            if (installing) return
            val available = _state.value as? UpdateState.Available ?: return
            installing = true
            _state.value = UpdateState.Downloading(available.update, 0)
            available.update
        }
        try {
            withContext(Dispatchers.IO) { downloadAndCommit(context.applicationContext, update) }
        } catch (e: CancellationException) {
            _state.value = UpdateState.Available(update)
            throw e
        } catch (e: Exception) {
            _state.value = UpdateState.Available(update, "Aktualizacja nie powiodła się: ${e.message}")
        } finally {
            synchronized(stateLock) { installing = false }
        }
    }

    internal fun installFailed(message: String?) {
        val s = _state.value
        if (s is UpdateState.Installing) _state.value = UpdateState.Available(s.update, message)
    }

    private fun open(url: String) = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 15_000
        readTimeout = 30_000
        setRequestProperty("User-Agent", "AceStepAndroid")
    }

    private fun fetchLatest(): Update? {
        val connection = open(LATEST)
        connection.setRequestProperty("Accept", "application/vnd.github+json")
        try {
            val code = connection.responseCode
            if (code == 404) return null // Nie ma jeszcze żadnego wydania.
            if (code != 200) throw IOException("GitHub odpowiedział kodem $code")
            val release = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
            val assets = release.getJSONArray("assets")
            val apk = (0 until assets.length()).map(assets::getJSONObject)
                .firstOrNull { it.getString("name").endsWith(".apk") } ?: return null
            return Update(
                version = release.getString("tag_name").removePrefix("v"),
                url = apk.getString("browser_download_url"),
                bytes = apk.getLong("size"),
                sha256 = apk.optString("digest").removePrefix("sha256:"),
            )
        } finally {
            connection.disconnect()
        }
    }

    private suspend fun downloadAndCommit(context: Context, update: Update) {
        val installer = context.packageManager.packageInstaller
        // Resztki po przerwanych próbach.
        installer.mySessions.forEach { runCatching { installer.abandonSession(it.sessionId) } }
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(update.bytes)
            // Gdy Android na to pozwala, kolejne aktualizacje idą bez okna systemowego.
            setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        try {
            installer.openSession(id).use { session ->
                val digest = MessageDigest.getInstance("SHA-256")
                val connection = open(update.url)
                try {
                    if (connection.responseCode != 200) throw IOException("serwer odpowiedział kodem ${connection.responseCode}")
                    session.openWrite("base.apk", 0, update.bytes).use { out ->
                        connection.inputStream.use { input ->
                            val buffer = ByteArray(1 shl 16)
                            var done = 0L
                            while (true) {
                                coroutineContext.ensureActive()
                                val n = input.read(buffer)
                                if (n < 0) break
                                out.write(buffer, 0, n)
                                digest.update(buffer, 0, n)
                                done += n
                                _state.value = UpdateState.Downloading(update, done)
                            }
                            if (done != update.bytes) throw IOException("połączenie zerwane")
                        }
                        session.fsync(out)
                    }
                } finally {
                    connection.disconnect()
                }
                val sha256 = digest.digest().joinToString("") { "%02x".format(it) }
                if (update.sha256.isNotEmpty() && sha256 != update.sha256) throw IOException("zła suma kontrolna")
                _state.value = UpdateState.Installing(update)
                // Instalator dopisuje wynik do intencji, więc musi być zmienna; odbiorca jest jawny i nieeksportowany.
                val result = PendingIntent.getBroadcast(
                    context, id, Intent(context, UpdateReceiver::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                )
                session.commit(result.intentSender)
            }
        } catch (e: Exception) {
            runCatching { installer.abandonSession(id) }
            throw e
        }
    }

    fun isNewer(candidate: String, installed: String): Boolean {
        fun parts(v: String): List<Int>? = v.split('.').map { it.toIntOrNull() ?: return null }
        val a = parts(candidate) ?: return false
        val b = parts(installed) ?: return false
        for (i in 0 until maxOf(a.size, b.size)) {
            val d = (a.getOrElse(i) { 0 }).compareTo(b.getOrElse(i) { 0 })
            if (d != 0) return d > 0
        }
        return false
    }
}

class UpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            PackageInstaller.STATUS_SUCCESS -> Unit
            PackageInstaller.STATUS_FAILURE_ABORTED -> Updater.installFailed(null)
            else -> Updater.installFailed(
                "Android odrzucił aktualizację: ${intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}",
            )
        }
    }
}
