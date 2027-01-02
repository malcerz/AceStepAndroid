package pl.malcerz.acestep.assistant

/**
 * Strażnik RAM przed load asystenta: wagi + cache KV (kvBytesPerToken × ctx) + margines
 * na system i bufory NPU muszą zmieścić się w wolnym RAM-ie (availMem). Czysta funkcja,
 * testowana jednostkowo; pomiar availMem robi wywołujący (arbiter) po zwolnieniu
 * silnika muzycznego, bo jego pamięć ma się wtedy liczyć jako wolna.
 */
data class AssistantRamVerdict(
    val requiredBytes: Long,
    val availableBytes: Long,
    val ok: Boolean,
    /** Komunikat po polsku, gdy [ok] jest false; pusty, gdy pamięci wystarcza. */
    val message: String,
)

object AssistantRam {
    /** Zapas na system, bufory FastRPC i fragmentację; jak krytyczny margines silnika muzycznego. */
    const val MARGIN_BYTES = 1_500_000_000L

    fun check(
        weightsBytes: Long,
        kvBytesPerToken: Long,
        ctx: Int,
        availableBytes: Long,
        marginBytes: Long = MARGIN_BYTES,
    ): AssistantRamVerdict {
        val required = weightsBytes + kvBytesPerToken * ctx.coerceAtLeast(0) + marginBytes
        val ok = availableBytes >= required
        return AssistantRamVerdict(
            requiredBytes = required,
            availableBytes = availableBytes,
            ok = ok,
            message = if (ok) "" else
                "Za mało wolnego RAM-u na asystenta: potrzeba około ${gb(required)}, " +
                    "a wolne jest ${gb(availableBytes)}. Zamknij inne aplikacje albo wybierz " +
                    "mniejszy model lub krótszy kontekst.",
        )
    }

    fun check(model: AssistantModel, ctx: Int, availableBytes: Long): AssistantRamVerdict =
        check(model.spec.bytes, model.kvBytesPerToken, ctx, availableBytes)

    private fun gb(bytes: Long): String = "%.1f GB".format(bytes / 1e9)
}
