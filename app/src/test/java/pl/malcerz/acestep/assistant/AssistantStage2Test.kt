package pl.malcerz.acestep.assistant

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Etap 2 pakiet 1: historia czatu, prompty wieloturowe/projektu, JSON projektu. */
class AssistantStage2Test {

    private fun msg(role: ChatRole, text: String, atMs: Long = 0) = ChatMessage(role, text, atMs)

    // --- Historia: serializacja ---

    @Test
    fun historyRoundTrip() {
        val messages = listOf(
            msg(ChatRole.USER, "Chcę piosenkę o Gdańsku 🎵", 1000),
            msg(ChatRole.ASSISTANT, "Jasne.\nJaki gatunek?", 2000),
            msg(ChatRole.USER, "Indie pop, po polsku.", 3000),
        )
        assertEquals(messages, AssistantChat.deserialize(AssistantChat.serialize(messages)))
        assertEquals(emptyList<ChatMessage>(), AssistantChat.deserialize(AssistantChat.serialize(emptyList())))
    }

    @Test
    fun historyCorruptFileGivesEmpty() {
        assertEquals(emptyList<ChatMessage>(), AssistantChat.deserialize(null))
        assertEquals(emptyList<ChatMessage>(), AssistantChat.deserialize(""))
        assertEquals(emptyList<ChatMessage>(), AssistantChat.deserialize("to nie jest json"))
        assertEquals(emptyList<ChatMessage>(), AssistantChat.deserialize("{\"version\":1}"))
        assertEquals(emptyList<ChatMessage>(), AssistantChat.deserialize("{\"messages\":42}"))
        assertEquals(emptyList<ChatMessage>(), AssistantChat.deserialize("[{\"role\":"))
    }

    @Test
    fun historySkipsBadEntriesAndReadsBareArray() {
        val raw = """[
            {"role":"user","text":"Cześć","atMs":5},
            {"role":"system","text":"pomijana"},
            {"role":"assistant"},
            42,
            {"role":"assistant","text":"Hej!","atMs":6}
        ]"""
        assertEquals(
            listOf(msg(ChatRole.USER, "Cześć", 5), msg(ChatRole.ASSISTANT, "Hej!", 6)),
            AssistantChat.deserialize(raw),
        )
    }

    // --- Historia: przycinanie ---

    @Test
    fun trimKeepsHistoryWithinBudget() {
        val messages = listOf(
            msg(ChatRole.USER, "krótkie"),
            msg(ChatRole.ASSISTANT, "też krótkie"),
            msg(ChatRole.USER, "ostatnie pytanie"),
        )
        val result = AssistantChat.trim(messages, budgetTokens = 2600)
        assertEquals(messages, result.messages)
        assertEquals(0, result.removedTurns)
    }

    @Test
    fun trimRemovesOldestPairsFirst() {
        // Każda wiadomość: 300 znaków = 100 tokenów + 8 narzutu.
        val long = "x".repeat(300)
        val messages = listOf(
            msg(ChatRole.USER, long, 1),
            msg(ChatRole.ASSISTANT, long, 2),
            msg(ChatRole.USER, long, 3),
            msg(ChatRole.ASSISTANT, long, 4),
            msg(ChatRole.USER, "ostatnie", 5),
        )
        // Budżet na jedną parę + ostatnie pytanie: 2*108 + (3+8) = 227.
        val result = AssistantChat.trim(messages, budgetTokens = 227)
        assertEquals(messages.drop(2), result.messages)
        assertEquals(1, result.removedTurns)
        assertTrue(AssistantChat.estimateTokens(result.messages) <= 227)
    }

    @Test
    fun trimNeverRemovesLastUserMessage() {
        val long = "x".repeat(3000)
        val messages = listOf(
            msg(ChatRole.USER, long, 1),
            msg(ChatRole.ASSISTANT, long, 2),
        )
        // Budżet mniejszy niż sama para, ale to ostatnia tura użytkownika.
        val result = AssistantChat.trim(messages, budgetTokens = 100)
        assertEquals(messages, result.messages)
        assertEquals(0, result.removedTurns)

        val single = listOf(msg(ChatRole.USER, long, 1))
        assertEquals(single, AssistantChat.trim(single, budgetTokens = 100).messages)
    }

    @Test
    fun trimRemovesOrphanAssistantAndCountsUserTurns() {
        val long = "x".repeat(300)
        val messages = listOf(
            msg(ChatRole.ASSISTANT, long, 1), // powitanie bez pytania
            msg(ChatRole.USER, long, 2),
            msg(ChatRole.USER, "ostatnie", 3),
        )
        val result = AssistantChat.trim(messages, budgetTokens = 100)
        assertEquals(listOf(messages[2]), result.messages)
        assertEquals(1, result.removedTurns)
    }

    @Test
    fun estimateTokensIsConservative() {
        assertEquals(0, AssistantChat.estimateTokens(""))
        assertEquals(1, AssistantChat.estimateTokens("abc"))
        assertEquals(100, AssistantChat.estimateTokens("x".repeat(300)))
        assertEquals(
            100 + AssistantChat.MESSAGE_OVERHEAD_TOKENS,
            AssistantChat.estimateTokens(listOf(msg(ChatRole.USER, "x".repeat(300)))),
        )
    }

    @Test
    fun historyBudgetSubtractsSystemAndAnswer() {
        // System 3000 znaków = 1000 tokenów: 4096 - 768 - 1000 - 8 = 2320.
        assertEquals(2320, AssistantChat.historyBudget("x".repeat(3000)))
        // Mały system nie przekracza sufitu budżetu historii.
        assertEquals(
            AssistantChat.HISTORY_TOKEN_BUDGET,
            AssistantChat.historyBudget("krótki system"),
        )
        // Ogromny system nie daje budżetu ujemnego.
        assertEquals(0, AssistantChat.historyBudget("x".repeat(30_000)))
    }

    // --- Prompty ---

    @Test
    fun chatPromptIsMultiTurnChatMl() {
        val prompt = AssistantPrompt.buildChat(
            ChatTemplate.CHATML,
            "System.",
            listOf(
                msg(ChatRole.USER, "Pierwsze?"),
                msg(ChatRole.ASSISTANT, "Odpowiedź."),
                msg(ChatRole.USER, "Drugie?"),
            ),
        )
        assertEquals(
            "<|im_start|>system\nSystem.<|im_end|>\n" +
                "<|im_start|>user\nPierwsze?<|im_end|>\n" +
                "<|im_start|>assistant\nOdpowiedź.<|im_end|>\n" +
                "<|im_start|>user\nDrugie?<|im_end|>\n" +
                "<|im_start|>assistant\n",
            prompt,
        )
    }

    @Test
    fun chatSystemIncludesKnowledge() {
        val withKnowledge = AssistantPrompt.chatSystem("ZASADA-TESTOWA")
        assertTrue(AssistantPrompt.SYSTEM_PL in withKnowledge)
        assertTrue("ZASADA-TESTOWA" in withKnowledge)
        val without = AssistantPrompt.chatSystem("  ")
        assertTrue(AssistantPrompt.SYSTEM_PL in without)
        assertFalse("Baza wiedzy" in without)
    }

    @Test
    fun projectPromptCarriesHistoryMarkerAndJsonInstruction() {
        val prompt = AssistantPrompt.buildProject(
            ChatTemplate.CHATML,
            "WIEDZA-TESTOWA",
            listOf(
                msg(ChatRole.USER, "Piosenka o morzu"),
                msg(ChatRole.ASSISTANT, "Indie pop?"),
            ),
            LyricsMode.GENERATED_PL,
        )
        assertTrue(AssistantPrompt.PROJECT_MARKER in prompt)
        assertTrue("WIEDZA-TESTOWA" in prompt)
        assertTrue("Użytkownik: Piosenka o morzu" in prompt)
        assertTrue("Asystent: Indie pop?" in prompt)
        assertTrue("\"vocalLanguage\"" in prompt)
        assertTrue("\"pl\"" in prompt)
        assertTrue(prompt.endsWith("<|im_start|>assistant\n"))
        // Jedna wiadomość user: transkrypcja nie udaje tur czatu.
        assertEquals(1, prompt.split("<|im_start|>user").size - 1)
    }

    @Test
    fun projectPromptModes() {
        val own = "Mój własny wers\nDrugi wers"
        val ownPrompt = AssistantPrompt.buildProject(
            ChatTemplate.CHATML, "", emptyList(), LyricsMode.OWN, ownLyrics = own,
        )
        assertTrue(own in ownPrompt)
        assertTrue("słowo w słowo" in ownPrompt)

        val enPrompt = AssistantPrompt.buildProject(
            ChatTemplate.CHATML, "", emptyList(), LyricsMode.GENERATED_EN,
        )
        assertTrue("po angielsku" in enPrompt)
        assertTrue("\"en\"" in enPrompt)

        val instrumentalPrompt = AssistantPrompt.buildProject(
            ChatTemplate.CHATML, "", emptyList(), LyricsMode.INSTRUMENTAL,
        )
        assertTrue("instrumentalny" in instrumentalPrompt)
        assertTrue("instrumental na true" in instrumentalPrompt)
    }

    // --- Projekt: parsowanie ---

    private fun ok(raw: String): ProjectParseResult.Ok {
        val result = parseProject(raw)
        assertTrue("oczekiwano Ok, jest $result", result is ProjectParseResult.Ok)
        return result as ProjectParseResult.Ok
    }

    @Test
    fun parseValidProject() {
        val result = ok(
            """
            {"title":"Morze","caption":"indie pop, acoustic guitar","lyrics":"[Verse]\nLa la",
             "vocalLanguage":"pl","bpm":96,"keyscale":"C major","timeSignature":"4",
             "durationSec":180,"instrumental":false}
            """.trimIndent(),
        )
        assertEquals(emptyList<String>(), result.errors)
        assertEquals(
            AssistantProject(
                title = "Morze",
                caption = "indie pop, acoustic guitar",
                lyrics = "[Verse]\nLa la",
                vocalLanguage = "pl",
                bpm = 96,
                keyscale = "C major",
                timeSignature = "4",
                durationSec = 180,
                instrumental = false,
            ),
            result.project,
        )
    }

    @Test
    fun parseStubExampleProject() {
        // Ten sam JSON zwraca atrapa native/stub/assistant_stub_jni.cpp.
        val result = ok(
            "{\"title\":\"Atrapa nad zatoką\",\"caption\":\"warm Polish indie pop, acoustic guitar, " +
                "soft female vocal, gentle drums, nostalgic mood, clean modern production\"," +
                "\"lyrics\":\"[Verse]\\nRano nad zatoką mgła się snuje\\n" +
                "Cisza pachnie solą i deszczem\\n[Chorus]\\nWracam tam, gdzie światło śpi\\n" +
                "Gdzie serce bije wolniej niż czas\"," +
                "\"vocalLanguage\":\"pl\",\"bpm\":96,\"keyscale\":\"C major\",\"timeSignature\":\"4\"," +
                "\"durationSec\":180,\"instrumental\":false}",
        )
        assertEquals(emptyList<String>(), result.errors)
        assertEquals("Atrapa nad zatoką", result.project.title)
    }

    @Test
    fun parseExtractsJsonFromFencesAndProse() {
        val result = ok(
            "Jasne, oto projekt:\n```json\n" +
                "{\"caption\":\"rock\",\"lyrics\":\"[Chorus] Hej\",\"durationSec\":120}\n" +
                "```\nMam nadzieję, że się podoba {i tyle}.",
        )
        assertEquals("rock", result.project.caption)
        assertEquals(120, result.project.durationSec)
        assertEquals(emptyList<String>(), result.errors)
    }

    @Test
    fun parseRepairsTypicalModelErrors() {
        val result = ok(
            """{"title":"X","caption":"pop","lyrics":"[Verse] La",
                "vocal_language":"Polish","bpm":"120","keyscale":"B♭ Major",
                "timesignature":"4/4","duration":179.6,"instrumental":"false",}""",
        )
        assertEquals(emptyList<String>(), result.errors)
        assertEquals("pl", result.project.vocalLanguage)
        assertEquals(120, result.project.bpm)
        assertEquals("Bb major", result.project.keyscale)
        assertEquals("4", result.project.timeSignature)
        assertEquals(180, result.project.durationSec)
        assertFalse(result.project.instrumental)
    }

    @Test
    fun parseMissingFieldsGetDefaults() {
        val result = ok("""{"caption":"ambient piano","instrumental":true}""")
        assertEquals(emptyList<String>(), result.errors)
        assertEquals("", result.project.title)
        assertEquals("", result.project.lyrics)
        assertEquals("", result.project.vocalLanguage)
        assertEquals(0, result.project.bpm)
        assertEquals("", result.project.keyscale)
        assertEquals("", result.project.timeSignature)
        assertEquals(AssistantProject.DEFAULT_DURATION_SEC, result.project.durationSec)
        assertTrue(result.project.instrumental)
    }

    @Test
    fun parseInstrumentalTagLyrics() {
        val result = ok("""{"caption":"synthwave","lyrics":"[Instrumental]","durationSec":200}""")
        assertTrue(result.project.instrumental)
        assertEquals("", result.project.lyrics)
        assertEquals(emptyList<String>(), result.errors)
    }

    @Test
    fun parseRejectsNonJson() {
        assertTrue(parseProject("Nie umiem przygotować projektu.") is ProjectParseResult.Failed)
        assertTrue(parseProject("") is ProjectParseResult.Failed)
        // Ucięta odpowiedź: obiekt niedomknięty.
        assertTrue(parseProject("""{"caption":"pop","lyrics":"[Verse]""") is ProjectParseResult.Failed)
        assertTrue(parseProject("{to nie jest json}") is ProjectParseResult.Failed)
    }

    @Test
    fun validationReportsPolishErrors() {
        val result = ok(
            """{"caption":"","lyrics":"","vocalLanguage":"polski-dlugi","bpm":500,
                "durationSec":5,"instrumental":false}""",
        )
        assertEquals(5, result.errors.size)
        assertTrue(result.errors.any { "caption" in it })
        assertTrue(result.errors.any { "lyrics" in it })
        assertTrue(result.errors.any { "bpm" in it })
        assertTrue(result.errors.any { "10–240" in it })
        assertTrue(result.errors.any { "Język wokalu" in it })
    }

    @Test
    fun validationAcceptsAutoValues() {
        val project = AssistantProject(
            caption = "pop", lyrics = "[Verse] La", bpm = 0, durationSec = 240,
        )
        assertEquals(emptyList<String>(), project.validationErrors())
        assertTrue(AssistantProject(caption = "pop", lyrics = "x", bpm = 29).validationErrors().isNotEmpty())
        assertTrue(AssistantProject(caption = "pop", lyrics = "x", durationSec = 241).validationErrors().isNotEmpty())
    }

    @Test
    fun grammarCoversSchemaFieldsInOrder() {
        val grammar = AssistantProjectJson.GRAMMAR
        assertTrue(grammar.startsWith("root ::="))
        val fields = listOf(
            "title", "caption", "lyrics", "vocalLanguage", "bpm",
            "keyscale", "timeSignature", "durationSec", "instrumental",
        )
        var position = -1
        for (field in fields) {
            val next = grammar.indexOf("\\\"$field\\\"", position + 1)
            assertTrue("pole $field w gramatyce po pozycji $position", next > position)
            position = next
        }
        // GBNF: sekwencja reguły nie może łamać się na linie (parser llama.cpp
        // kończy regułę na znaku nowej linii) — root musi być jedną linią.
        val rootLine = grammar.lineSequence().first()
        for (field in fields) assertTrue("pole $field w linii root", "\\\"$field\\\"" in rootLine)
        assertTrue("\"300\"" in grammar)
        assertTrue("\"240\"" in grammar)
    }

    // --- Tryb OWN: zachowanie słów ---

    @Test
    fun ownLyricsPreservedWithAddedTags() {
        val own = "Rano nad zatoką mgła się snuje,\ncisza pachnie solą i deszczem."
        val project = "[Verse]\nRano nad zatoką mgła się snuje\ncisza pachnie solą i deszczem\n" +
            "[Chorus]\nRano nad zatoką mgła się snuje"
        // Dopisany refren z powtórzonymi słowami to już inne słowa w sekwencji.
        assertFalse(ownLyricsPreserved(own, project))
        assertTrue(
            ownLyricsPreserved(
                own,
                "[Verse]\nRano nad zatoką mgła się snuje,\ncisza pachnie solą i deszczem.",
            ),
        )
    }

    @Test
    fun ownLyricsPreservedIgnoresCaseAndEdgePunctuation() {
        assertTrue(ownLyricsPreserved("Hej, świecie!", "[Intro]\nhej świecie"))
        assertTrue(ownLyricsPreserved("", "[Instrumental]"))
        assertFalse(ownLyricsPreserved("", "[Verse] cokolwiek"))
        assertFalse(ownLyricsPreserved("Hej świecie", "[Verse] Hej piękny świecie"))
        assertFalse(ownLyricsPreserved("Hej świecie", "[Verse] Hej"))
        assertFalse(ownLyricsPreserved("Hej świecie", "[Verse] Świecie hej"))
    }
}
