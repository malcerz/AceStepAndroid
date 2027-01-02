package pl.malcerz.acestep.assistant

/**
 * Budowanie promptu z szablonu czatu modelu. Czysty Kotlin: JNI dostaje gotowy tekst,
 * a tokeny specjalne rozpoznaje parse_special=true po stronie natywnej.
 */
object AssistantPrompt {
    const val SYSTEM_PL =
        "Jesteś asystentem muzycznym w aplikacji Ace-Step na telefonie. Pomagasz wymyślać " +
            "piosenki: opisy stylu, teksty, tempo i tonację. Odpowiadaj po polsku, konkretnie " +
            "i krótko, chyba że użytkownik poprosi o więcej."

    fun build(template: ChatTemplate, system: String, user: String): String = when (template) {
        ChatTemplate.CHATML -> buildString {
            append("<|im_start|>system\n").append(system.trim()).append("<|im_end|>\n")
            append("<|im_start|>user\n").append(user.trim()).append("<|im_end|>\n")
            append("<|im_start|>assistant\n")
        }
    }

    /** Prompt testowy spike'a: system asystenta muzycznego + pytanie użytkownika. */
    fun spike(model: AssistantModel, question: String): String =
        build(model.chatTemplate, SYSTEM_PL, question)
}
