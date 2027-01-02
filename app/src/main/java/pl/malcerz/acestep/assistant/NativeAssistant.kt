package pl.malcerz.acestep.assistant

/**
 * Wołane tylko w procesie ":assistant". Napisy jako UTF-8, patrz native/assistant_jni.cpp.
 * Parsowanie statystyk i backendInfo jest w [AssistantStats.kt], poza tym obiektem,
 * żeby testy jednostkowe nie ładowały biblioteki natywnej.
 */
object NativeAssistant {
    interface Listener {
        /** Kawałek wygenerowanego tekstu (UTF-8, może dzielić znak). false = przerwij. */
        fun onToken(piece: ByteArray): Boolean
    }

    init {
        System.loadLibrary("assistant_jni")
    }

    /**
     * [devices]: "HTP0:0,HTP0:1" (domyślnie, gdy puste), "HTP0:0" albo "CPU".
     * [backendsDir]: applicationInfo.nativeLibraryDir (tam leży skel DSP).
     * [logPath]: plik logu asystenta (dopisywany). [nCtx] <= 0 znaczy 4096,
     * [nThreads] <= 0 znaczy 4. Zwraca handle != 0 albo rzuca RuntimeException.
     * Lista urządzeń HTP jest ustalana przy pierwszym load w procesie, więc zmiana
     * modelu albo urządzeń wymaga nowego procesu (robi to [AssistantClient]).
     */
    external fun load(
        modelPath: ByteArray, backendsDir: ByteArray, logPath: ByteArray,
        devices: ByteArray, nCtx: Int, nThreads: Int,
    ): Long

    /** Linie klucz=wartość: devices, model, layers, ctx, loadMs, availableDevices. */
    external fun backendInfo(handle: Long): ByteArray

    /**
     * [prompt]: gotowy tekst z szablonem czatu (tokeny specjalne są rozpoznawane,
     * parse_special=true po stronie natywnej). [grammar]: gramatyka GBNF (root "root")
     * wymuszająca kształt odpowiedzi, np. JSON projektu; pusta = brak ograniczeń.
     * Gramatyka jest pierwszym samplerem w łańcuchu, więc działa też przy greedy
     * (temperature <= 0). Zwraca [tekst, statystyki klucz=wartość] albo null po
     * anulowaniu; statystyki po anulowaniu czyta się przez [stats].
     * Błąd (też wadliwa gramatyka) = RuntimeException.
     */
    external fun generate(
        handle: Long, prompt: ByteArray, grammar: ByteArray, maxTokens: Int,
        temperature: Float, topP: Float, topK: Int, seed: Long,
        listener: Listener,
    ): Array<ByteArray>?

    external fun cancel(handle: Long)

    /** Statystyki ostatniego generate (przed pierwszym: samo load). */
    external fun stats(handle: Long): ByteArray

    /** Zwalnia model i sesje NPU. Nie wołać w trakcie generate. */
    external fun release(handle: Long)
}
