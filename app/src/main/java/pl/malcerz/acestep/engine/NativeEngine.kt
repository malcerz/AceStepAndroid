package pl.malcerz.acestep.engine

/** Wołane tylko w procesie ":engine". Napisy jako UTF-8, patrz native/acestep_jni.cpp. */
object NativeEngine {
    interface Listener {
        fun onProgress(stage: String, step: Int, total: Int)
    }

    init {
        System.loadLibrary("acestep_jni")
    }

    external fun redirectLogs(path: ByteArray)

    external fun create(
        textEnc: ByteArray, lm: ByteArray, dit: ByteArray, vae: ByteArray,
        backendsDir: ByteArray, backend: ByteArray, threads: Int,
    ): Long

    external fun backendName(handle: Long): ByteArray
    external fun cancel(handle: Long)
    external fun destroy(handle: Long)

    /** Zwraca [opis, tekst, tonacja, język, "bpm|metrum|seed|sekundy"] albo null po anulowaniu. */
    external fun generate(
        handle: Long, caption: ByteArray, lyrics: ByteArray, language: ByteArray, keyscale: ByteArray,
        duration: Float, bpm: Int, seed: Long, simpleMode: Boolean, outPath: ByteArray, listener: Listener,
    ): Array<ByteArray>?
}
