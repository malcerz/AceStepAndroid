package pl.malcerz.acestep

import android.content.Context
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import pl.malcerz.acestep.assistant.AssistantClient
import pl.malcerz.acestep.assistant.AssistantLoadRequest
import pl.malcerz.acestep.assistant.AssistantModel
import pl.malcerz.acestep.assistant.AssistantRam
import pl.malcerz.acestep.assistant.AssistantState
import pl.malcerz.acestep.data.ModelStore
import pl.malcerz.acestep.data.Ram
import pl.malcerz.acestep.engine.EngineClient

/** Wynik operacji arbitra; [Rejected.message] jest gotowy do pokazania użytkownikowi. */
sealed interface ArbiterResult {
    data object Ok : ArbiterResult
    data class Rejected(val message: String) : ArbiterResult
}

/**
 * Jeden silnik naraz: asystent i silnik muzyczny dzielą NPU i RAM, więc przed load
 * asystenta zwalniamy silnik muzyczny (z potwierdzeniem śmierci procesu), a przed
 * generowaniem muzyki zwalniamy asystenta. Operacje są serializowane mutexem;
 * wołać z wątku głównego (klienci tego wymagają), czekanie jest suspendujące.
 */
class EngineArbiter(
    private val context: Context,
    private val engine: EngineClient,
    private val assistant: AssistantClient,
    private val models: ModelStore,
) {
    private val mutex = Mutex()

    /**
     * Zwalnia silnik muzyczny, sprawdza RAM i startuje load asystenta. Sam load jest
     * asynchroniczny: postęp i wynik widać w [AssistantClient.state] (Loading -> Ready
     * albo Failed). Ok znaczy "load przyjęty", nie "model gotowy".
     */
    suspend fun loadAssistant(
        model: AssistantModel,
        devices: String = AssistantLoadRequest.DEFAULT_DEVICES,
        nCtx: Int = model.defaultCtx,
        nThreads: Int = AssistantLoadRequest.DEFAULT_THREADS,
    ): ArbiterResult = mutex.withLock {
        val request = AssistantLoadRequest(
            modelId = model.id,
            modelPath = models.file(model.spec).path,
            devices = devices,
            nCtx = nCtx,
            nThreads = nThreads,
        )
        // Ta sama konfiguracja już gotowa: nie ruszamy ani silnika muzycznego, ani RAM-u.
        if (assistant.readyModelId == model.id && assistant.currentConfig == request.config) {
            return ArbiterResult.Ok
        }
        if (assistant.state.value is AssistantState.Loading ||
            assistant.state.value is AssistantState.Generating
        ) {
            return ArbiterResult.Rejected("Asystent jest zajęty. Poczekaj albo przerwij bieżącą pracę.")
        }
        if (!models.isReady(model.spec)) {
            return ArbiterResult.Rejected(
                "Model asystenta nie jest pobrany albo nie przeszedł weryfikacji. Pobierz go na karcie Asystent.",
            )
        }
        // Inny model asystenta w RAM też musi zniknąć przed pomiarem pamięci.
        if (!assistant.shutdownAndAwait()) {
            return ArbiterResult.Rejected(
                "Poprzedni proces asystenta nie zakończył się. Spróbuj ponownie za chwilę.",
            )
        }
        if (!engine.shutdownAndAwait()) {
            return ArbiterResult.Rejected(
                "Proces silnika muzycznego nie zakończył się, więc nie wczytuję asystenta. " +
                    "Spróbuj ponownie za chwilę.",
            )
        }
        // Jądro zwalnia bufory NPU i RAM chwilę po śmierci procesów; pomiar dopiero po tym.
        delay(SETTLE_MS)
        val ram = Ram.read(context)
        val verdict = AssistantRam.check(model, nCtx, ram.totalBytes - ram.usedBytes)
        if (!verdict.ok) return ArbiterResult.Rejected(verdict.message)
        if (assistant.load(request)) ArbiterResult.Ok
        else ArbiterResult.Rejected("Asystent jest zajęty. Poczekaj albo przerwij bieżącą pracę.")
    }

    /**
     * Zwalnia asystenta przed generowaniem muzyki. Ok znaczy, że proces asystenta
     * zniknął (albo go nie było) i silnik muzyczny może startować.
     */
    suspend fun prepareForMusic(): ArbiterResult = mutex.withLock {
        val wasRunning = assistant.assistantPid != 0
        if (assistant.shutdownAndAwait()) {
            if (wasRunning) delay(SETTLE_MS)
            ArbiterResult.Ok
        } else {
            ArbiterResult.Rejected(
                "Proces asystenta nie zakończył się, więc nie startuję generowania muzyki. " +
                    "Spróbuj ponownie za chwilę.",
            )
        }
    }

    private companion object {
        const val SETTLE_MS = 400L
    }
}
