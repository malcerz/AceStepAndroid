package pl.malcerz.acestep.data

import android.content.Context
import android.os.Environment
import kotlinx.coroutines.ensureActive
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

/**
 * Pliki GGUF modeli muzycznych z https://huggingface.co/Serveurperso/ACE-Step-1.5-GGUF (MIT)
 * oraz modeli asystenta (Modele/LLM, własne repozytoria i rewizje w [Spec.downloadUrl]).
 */
class ModelStore(context: Context) {
    /**
     * [bytes] i [sha256] opisują dokładnie ten plik, na którym silnik był testowany w CI.
     * [folder] to jawny folder w pamięci telefonu względem jej korzenia; [downloadUrl]
     * null znaczy repozytorium modeli muzycznych, inaczej pełny URL przypięty do rewizji.
     */
    data class Spec(
        val fileName: String,
        val label: String,
        val bytes: Long,
        val sha256: String,
        val folder: String = FOLDER,
        val downloadUrl: String? = null,
    ) {
        val url get() = downloadUrl ?: "$BASE_URL/$fileName"
    }

    /** Jawny folder modeli muzycznych w pamięci telefonu. Przeżywa odinstalowanie aplikacji. */
    val dir = File(Environment.getExternalStorageDirectory(), FOLDER)

    /** Folder konkretnego modelu; dla muzycznych to [dir], dla asystenta Modele/LLM. */
    fun dirFor(spec: Spec) = File(Environment.getExternalStorageDirectory(), spec.folder)

    /** Tu modele trzymała wersja 0.1.0. */
    private val legacyDir = File(context.filesDir, "models")

    /**
     * Znaczniki weryfikacji SHA-256: nazwa pliku -> "rozmiar:mtime:sha256".
     * Folder modeli jest współdzielony, więc sam rozmiar nie dowodzi, że plik jest
     * tym, który pobraliśmy; znacznik pozwala nie liczyć sumy przy każdym starcie,
     * dopóki plik się nie zmieni.
     */
    private val verified = context.applicationContext
        .getSharedPreferences("model-verification", Context.MODE_PRIVATE)

    fun hasAccess() = Environment.isExternalStorageManager()

    fun file(spec: Spec) = File(dirFor(spec), spec.fileName)
    fun partial(spec: Spec) = File(dirFor(spec), spec.fileName + ".part")
    fun legacy(spec: Spec) = File(legacyDir, spec.fileName)

    /** Plik o właściwym rozmiarze leży na miejscu, ale suma może być jeszcze niesprawdzona. */
    fun isPresent(spec: Spec): Boolean {
        val f = file(spec)
        return !isSymlink(f) && f.isFile && f.length() == spec.bytes
    }

    /** Gotowy do użycia: właściwy rozmiar, nie symlink i suma zweryfikowana dla tego mtime. */
    fun isReady(spec: Spec): Boolean {
        if (!isPresent(spec)) return false
        val f = file(spec)
        return verified.getString(spec.fileName, null) == stamp(spec, f)
    }

    /** Pobrany przez wersję 0.1.0 i jeszcze nieprzeniesiony do [dir]. */
    fun isLegacy(spec: Spec) =
        !isReady(spec) && !isSymlink(legacy(spec)) && legacy(spec).length() == spec.bytes

    fun missing(composer: Composer, synth: Synth) = required(composer, synth).filterNot(::isReady)

    /**
     * Liczy SHA-256 pliku modelu i przy zgodności zapisuje znacznik weryfikacji.
     * Wołać tylko, gdy [isPresent] i nie [isReady] — to kilka GB odczytu.
     */
    suspend fun verify(spec: Spec): Boolean {
        if (!isPresent(spec)) return false
        if (sha256(file(spec)) != spec.sha256) return false
        markVerified(spec)
        return true
    }

    /** Znacznik po pobraniu: suma była właśnie sprawdzona na pliku .part przed rename. */
    fun markVerified(spec: Spec) {
        verified.edit().putString(spec.fileName, stamp(spec, file(spec))).apply()
    }

    fun delete(spec: Spec) {
        file(spec).delete()
        partial(spec).delete()
        verified.edit().remove(spec.fileName).apply()
    }

    /** Usuwa z prywatnego folderu to, co jest już w [dir], oraz niedokończone pobrania. */
    fun cleanLegacy() {
        ALL.filter(::isReady).forEach { legacy(it).delete() }
        legacyDir.listFiles { f -> f.name.endsWith(".part") }?.forEach { it.delete() }
    }

    private fun stamp(spec: Spec, f: File) = "${f.length()}:${f.lastModified()}:${spec.sha256}"

    companion object {
        const val FOLDER = "Modele/Music"
        const val LLM_FOLDER = "Modele/LLM"
        private const val BASE_URL = "https://huggingface.co/Serveurperso/ACE-Step-1.5-GGUF/resolve/666ac70204440867d8c01ba4b119cc79c95b370a"

        /** Symlink w folderze współdzielonym mógłby wskazać silnikowi cudzy plik. */
        fun isSymlink(f: File): Boolean = Files.isSymbolicLink(f.toPath())

        suspend fun sha256(file: File): String {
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

        val TEXT_ENCODER = Spec("Qwen3-Embedding-0.6B-Q8_0.gguf", "Koder tekstu", 784_144_960L, "972f23255e46adfe744a0eb9a0039f3c63988f65753b0968d776e8b27168c321")
        val LM_SMALL = Spec("acestep-5Hz-lm-0.6B-Q8_0.gguf", "Kompozytor 0.6B", 709_846_656L, "bdaf9e292d4470f31c19cafeaca1b74936a114667e3a85e5d33b65247e9908ec")
        val LM_4B = Spec("acestep-5Hz-lm-4B-Q8_0.gguf", "Kompozytor 4B", 4_457_323_648L, "972f91147a167f0c041f1b158d67985a82c0f6a852e68cdf70e46030cf08b1bc")
        val LM_LARGE = Spec("acestep-5Hz-lm-1.7B-Q8_0.gguf", "Kompozytor 1.7B", 1_975_837_568L, "726f99a82f050b32ebc5c5e36acaa9d7acd06bfe5e579a62b00e0d0d6d0b7ec6")
        val DIT = Spec("acestep-v15-turbo-Q8_0.gguf", "Synteza (DiT turbo)", 2_549_528_000L, "288f708a61cfc241013a98a62f98ba331f83fe34d0d3559acdd9b0f6a2f7cd6b")
        val DIT_XL = Spec("acestep-v15-xl-turbo-Q8_0.gguf", "Synteza (DiT XL turbo)", 5_305_828_736L, "4f1044fb646374fb5730e10f64325766883eb2fc02a643c1b403f2d61f39dc19")
        val DIT_XL_SFT = Spec("acestep-v15-xl-sft-Q8_0.gguf", "Synteza (DiT XL SFT)", 5_305_828_704L, "d7b06fadab214375ef5ebcfa44bf4a10489ea364b119f5b9ecbcd870408bdab9")
        val VAE = Spec("vae-BF16.gguf", "Dekoder dźwięku (VAE)", 337_420_928L, "0599862ac5d15cd308e1d2e368373aea6c02e25ebd1737ad4a4562a0901b0ef8")

        val ALL = listOf(TEXT_ENCODER, DIT, DIT_XL, DIT_XL_SFT, VAE, LM_SMALL, LM_LARGE, LM_4B)
        fun required(composer: Composer, synth: Synth) = listOf(TEXT_ENCODER, synth.spec, VAE, composer.spec)
    }
}

/** Model językowy, który układa kompozycję i rozszerza opisy. */
enum class Composer(val label: String, val spec: ModelStore.Spec, val note: String) {
    SMALL("0.6B", ModelStore.LM_SMALL, "Najszybszy"),
    MEDIUM("1.7B", ModelStore.LM_LARGE, "Zalecany"),
    LARGE("4B", ModelStore.LM_4B, "Najlepiej rozumie opisy, najwolniejszy"),
}

/** Model dyfuzyjny, który zamienia kompozycję w dźwięk. */
enum class Synth(val label: String, val spec: ModelStore.Spec, val steps: Int, val shift: Double, val note: String) {
    TURBO("DiT turbo", ModelStore.DIT, 8, 3.0, "Najszybszy"),
    XL_TURBO("DiT XL turbo", ModelStore.DIT_XL, 8, 3.0, "Bogatsze brzmienie"),
    XL_SFT("DiT XL SFT", ModelStore.DIT_XL_SFT, 50, 1.0, "Najcięższy: 50 kroków zamiast 8, synteza trwa kilkanaście razy dłużej"),
}
