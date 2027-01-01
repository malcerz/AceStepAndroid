package pl.malcerz.acestep.data

import android.content.Context
import android.os.Environment
import java.io.File

/** Pliki GGUF z https://huggingface.co/Serveurperso/ACE-Step-1.5-GGUF (MIT). */
class ModelStore(context: Context) {
    /** [bytes] i [sha256] opisują dokładnie ten plik, na którym silnik był testowany w CI. */
    data class Spec(val fileName: String, val label: String, val bytes: Long, val sha256: String) {
        val url get() = "$BASE_URL/$fileName"
    }

    /** Jawny folder w pamięci telefonu. Przeżywa odinstalowanie aplikacji. */
    val dir = File(Environment.getExternalStorageDirectory(), FOLDER)

    /** Tu modele trzymała wersja 0.1.0. */
    private val legacyDir = File(context.filesDir, "models")

    fun hasAccess() = Environment.isExternalStorageManager()

    fun file(spec: Spec) = File(dir, spec.fileName)
    fun partial(spec: Spec) = File(dir, spec.fileName + ".part")
    fun isReady(spec: Spec) = file(spec).length() == spec.bytes
    fun legacy(spec: Spec) = File(legacyDir, spec.fileName)
    /** Pobrany przez wersję 0.1.0 i jeszcze nieprzeniesiony do [dir]. */
    fun isLegacy(spec: Spec) = !isReady(spec) && legacy(spec).length() == spec.bytes
    fun missing(composer: Composer, synth: Synth) = required(composer, synth).filterNot(::isReady)

    fun delete(spec: Spec) {
        file(spec).delete()
        partial(spec).delete()
    }

    /** Usuwa z prywatnego folderu to, co jest już w [dir], oraz niedokończone pobrania. */
    fun cleanLegacy() {
        ALL.filter(::isReady).forEach { legacy(it).delete() }
        legacyDir.listFiles { f -> f.name.endsWith(".part") }?.forEach { it.delete() }
    }

    companion object {
        const val FOLDER = "Modele/Music"
        private const val BASE_URL = "https://huggingface.co/Serveurperso/ACE-Step-1.5-GGUF/resolve/666ac70204440867d8c01ba4b119cc79c95b370a"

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
