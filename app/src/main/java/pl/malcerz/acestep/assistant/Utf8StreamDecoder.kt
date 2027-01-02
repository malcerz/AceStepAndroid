package pl.malcerz.acestep.assistant

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/**
 * Składa kawałki UTF-8 ze streamingu tokenów: kawałek może dzielić znak, więc
 * niedokończone bajty czekają na następny kawałek zamiast zamieniać się w "�".
 * Niepoprawne sekwencje też dają "�", ale nie gubią reszty tekstu.
 */
class Utf8StreamDecoder {
    private val decoder = StandardCharsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPLACE)
        .onUnmappableCharacter(CodingErrorAction.REPLACE)
    private var pending = ByteArray(0)

    fun reset() {
        decoder.reset()
        pending = ByteArray(0)
    }

    /** Zwraca tekst, który da się już pokazać; może być pusty w środku znaku. */
    fun decode(piece: ByteArray): String {
        val bytes = if (pending.isEmpty()) piece else pending + piece
        val input = ByteBuffer.wrap(bytes)
        // Znak UTF-8 to co najmniej bajt, więc tyle znaków zawsze wystarczy.
        val output = CharBuffer.allocate(bytes.size + 1)
        decoder.decode(input, output, false)
        pending = ByteArray(input.remaining()).also { input.get(it) }
        output.flip()
        return output.toString()
    }
}
