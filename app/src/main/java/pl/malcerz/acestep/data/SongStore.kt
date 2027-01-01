package pl.malcerz.acestep.data

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class Song(
    val id: String,
    val title: String,
    val prompt: String,
    val caption: String,
    val lyrics: String,
    val keyscale: String,
    val language: String,
    val bpm: Int,
    val seed: Long,
    val durationSeconds: Int,
    val backend: String,
    val generationSeconds: Int,
    val createdAt: Long,
    val models: String = "",
    /** Szczyt zajętego RAM-u całego telefonu i przyrost od startu; 0 w piosenkach sprzed 0.3.0. */
    val ramPeakBytes: Long = 0,
    val ramGrowthBytes: Long = 0,
) {
    fun toJson(): String = JSONObject()
        .put("id", id).put("title", title).put("prompt", prompt).put("caption", caption).put("lyrics", lyrics)
        .put("keyscale", keyscale).put("language", language).put("bpm", bpm).put("seed", seed)
        .put("duration", durationSeconds).put("backend", backend)
        .put("generationSeconds", generationSeconds).put("createdAt", createdAt)
        .put("models", models).put("ramPeak", ramPeakBytes).put("ramGrowth", ramGrowthBytes)
        .toString(2)

    companion object {
        fun fromJson(text: String): Song = JSONObject(text).run {
            Song(
                id = getString("id"), title = getString("title"), prompt = optString("prompt"),
                caption = optString("caption"), lyrics = optString("lyrics"), keyscale = optString("keyscale"),
                language = optString("language"), bpm = optInt("bpm"), seed = optLong("seed"),
                durationSeconds = optInt("duration"), backend = optString("backend"),
                generationSeconds = optInt("generationSeconds"), createdAt = optLong("createdAt"),
                models = optString("models"), ramPeakBytes = optLong("ramPeak"), ramGrowthBytes = optLong("ramGrowth"),
            )
        }

        fun titleFrom(prompt: String): String {
            val line = prompt.trim().lineSequence().firstOrNull().orEmpty()
            val short = if (line.length <= 48) line else line.take(48).substringBeforeLast(' ') + "…"
            return short.replaceFirstChar { it.uppercase() }.ifEmpty { "Bez tytułu" }
        }
    }
}

/** Para plików na piosenkę: <id>.wav i <id>.json. JSON powstaje ostatni, więc oznacza komplet. */
class SongStore(private val context: Context) {
    val dir = File(context.filesDir, "songs").apply { mkdirs() }

    fun newId(): String = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date())
    fun audio(song: Song) = File(dir, "${song.id}.wav")

    fun save(song: Song, rendered: File) {
        if (!rendered.renameTo(audio(song))) throw IOException("Nie można zapisać piosenki")
        val tmp = File(dir, "${song.id}.json.tmp")
        tmp.writeText(song.toJson())
        if (!tmp.renameTo(File(dir, "${song.id}.json"))) throw IOException("Nie można zapisać opisu piosenki")
    }

    fun list(): List<Song> = dir.listFiles { f -> f.extension == "json" }.orEmpty()
        .mapNotNull { f -> runCatching { Song.fromJson(f.readText()) }.getOrNull() }
        .filter { audio(it).exists() }
        .sortedByDescending { it.createdAt }

    fun delete(song: Song) {
        File(dir, "${song.id}.json").delete()
        audio(song).delete()
    }

    fun shareUri(song: Song): Uri =
        FileProvider.getUriForFile(context, "${context.packageName}.files", audio(song), fileName(song))

    /** Kopiuje do publicznego folderu Music/AceStep. */
    fun exportToMusic(song: Song) {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, fileName(song))
            put(MediaStore.Audio.Media.MIME_TYPE, "audio/x-wav")
            put(MediaStore.Audio.Media.RELATIVE_PATH, "Music/AceStep")
            put(MediaStore.Audio.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("System odrzucił zapis")
        try {
            val out = resolver.openOutputStream(uri) ?: throw IOException("Nie można otworzyć pliku")
            out.use { o -> audio(song).inputStream().use { it.copyTo(o) } }
            resolver.update(uri, ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
    }

    private fun fileName(song: Song): String {
        val safe = song.title.map { if (it.isLetterOrDigit() || it == ' ' || it == '-') it else ' ' }
            .joinToString("").trim().replace(Regex(" +"), " ").ifEmpty { "AceStep" }
        return "$safe ${song.id}.wav"
    }
}
