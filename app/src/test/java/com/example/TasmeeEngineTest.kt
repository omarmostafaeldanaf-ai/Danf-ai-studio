package com.example

import com.example.data.model.Ayah
import com.example.data.model.normalizeArabicForSearch
import com.example.tasmee.MutashabihatCatalog
import com.example.tasmee.TILAWA_V6_LITE_ASSETS
import com.example.tasmee.TILAWA_V6_LITE_TOTAL_BYTES
import com.example.tasmee.TasmeeAudioRecorder
import com.example.tasmee.TasmeeEngine
import com.example.tasmee.TasmeeWordStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TasmeeEngineTest {

    private fun ayah(surahId: Int, surahName: String, num: Int, text: String, page: Int = 1): Ayah = Ayah(
        globalNumber = surahId * 100 + num,
        numberInSurah = num,
        surahId = surahId,
        surahName = surahName,
        text = text,
        normalizedText = normalizeArabicForSearch(text),
        page = page,
        juz = 1,
        hizbQuarter = 1,
        hasSajda = false,
        showBasmalahBefore = false
    )

    private val sampleAyahs = listOf(
        ayah(1, "سُورَةُ ٱلْفَاتِحَةِ", 1, "بِسْمِ ٱللَّهِ ٱلرَّحْمَٰنِ ٱلرَّحِيمِ", 1),
        ayah(1, "سُورَةُ ٱلْفَاتِحَةِ", 2, "ٱلْحَمْدُ لِلَّهِ رَبِّ ٱلْعَٰلَمِينَ", 1),
        ayah(1, "سُورَةُ ٱلْفَاتِحَةِ", 3, "ٱلرَّحْمَٰنِ ٱلرَّحِيمِ", 1),
        ayah(2, "سُورَةُ البَقَرَةِ", 2, "ذَٰلِكَ ٱلْكِتَٰبُ لَا رَيْبَ فِيهِ هُدًى لِّلْمُتَّقِينَ", 2),
        ayah(37, "سُورَةُ الصَّافَّاتِ", 182, "وَٱلْحَمْدُ لِلَّهِ رَبِّ ٱلْعَٰلَمِينَ", 452),
        ayah(10, "سُورَةُ يُونُسَ", 65, "وَلَا يَحْزُنكَ قَوْلُهُمْ", 216),
        ayah(36, "سُورَةُ يسٓ", 76, "فَلَا يَحْزُنكَ قَوْلُهُمْ", 445),
        ayah(112, "سُورَةُ الإِخۡلَاصِ", 1, "قُلْ هُوَ ٱللَّهُ أَحَدٌ", 604)
    )

    @Test
    fun wordsMatch_handlesDiacriticsAndUthmaniOrthography_whileKeepingWawVsFaStrict() {
        assertTrue(TasmeeEngine.wordsMatch("الحمد", "ٱلْحَمْدُ"))
        assertTrue(TasmeeEngine.wordsMatch("العالمين", "ٱلْعَٰلَمِينَ"))
        assertTrue(TasmeeEngine.wordsMatch("الرحمن", "ٱلرَّحْمَٰنِ"))
        assertTrue(TasmeeEngine.wordsMatch("الكتاب", "ٱلْكِتَٰبُ"))
        assertFalse("Must distinguish ولا vs فلا", TasmeeEngine.wordsMatch("ولا", "فلا"))
    }

    @Test
    fun autoDetectStart_findsCorrectSurahPageAndAyah_andSkipsLeadingBasmalah() {
        val baqarah = TasmeeEngine.autoDetectStart("ذلك الكتاب لا ريب فيه", sampleAyahs)
        assertNotNull(baqarah)
        assertEquals(2, baqarah!!.surahId)
        assertEquals(2, baqarah.startAyahNumber)
        assertEquals(2, baqarah.page)

        val ikhlasWithBasmalah = TasmeeEngine.autoDetectStart(
            "بسم الله الرحمن الرحيم قل هو الله أحد",
            sampleAyahs
        )
        assertNotNull(ikhlasWithBasmalah)
        assertEquals(112, ikhlasWithBasmalah!!.surahId)
        assertEquals(1, ikhlasWithBasmalah.startAyahNumber)
        assertEquals(604, ikhlasWithBasmalah.page)
    }

    @Test
    fun processTranscriptChunk_advancesMatchedWordsAndPausesOnMistakeWithMutashabihat() {
        val yasinAyah = listOf(sampleAyahs.first { it.surahId == 36 })
        val words = TasmeeEngine.tokenizeAyahs(yasinAyah)

        // Recite "ولا" instead of "فلا" -> classic mutashabiha mistake!
        val outcome = TasmeeEngine.processTranscriptChunk(
            words = words,
            startWordIndex = 0,
            spokenTranscript = "ولا يحزنك قولهم",
            allAyahs = sampleAyahs
        )
        assertNotNull("Expected mistake on ولا vs فلا", outcome.mistake)
        assertEquals(0, outcome.mistake!!.wordIndex)
        assertEquals(TasmeeWordStatus.MISTAKE, outcome.updatedWords[0].status)
        assertTrue("Expected mutashabihat entries for Yasin 36:76", outcome.mistake.mutashabihatCount >= 2)
        assertFalse(outcome.completed)

        // Recite correctly -> completes cleanly
        val okOutcome = TasmeeEngine.processTranscriptChunk(
            words = words,
            startWordIndex = 0,
            spokenTranscript = "فلا يحزنك قولهم",
            allAyahs = sampleAyahs
        )
        assertEquals(null, okOutcome.mistake)
        assertTrue(okOutcome.completed)
        assertTrue(okOutcome.updatedWords.all { it.status == TasmeeWordStatus.MATCHED })
    }

    @Test
    fun mutashabihatCatalog_resolvesCuratedGroupEntries() {
        val entries = MutashabihatCatalog.findForAyah(1, 2, sampleAyahs)
        assertTrue("Expected Al-Fatiha 1:2 to link to As-Saffat 37:182", entries.size >= 2)
        assertTrue(entries.any { it.isCurrent && it.ayah.surahId == 1 && it.ayah.numberInSurah == 2 })
        assertTrue(entries.any { !it.isCurrent && it.ayah.surahId == 37 && it.ayah.numberInSurah == 182 })
    }

    @Test
    fun wavEncoder_writesValidRiffWaveHeader() {
        val pcm = ByteArray(3200) { 0x11 }
        val wav = TasmeeAudioRecorder.encodePcm16ToWav(pcm)
        assertEquals(44 + pcm.size, wav.size)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(wav, 12, 4, Charsets.US_ASCII))
        assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))
    }

    @Test
    fun tilawaLiteAssets_sumToVerifiedBundleSize() {
        assertEquals(3, TILAWA_V6_LITE_ASSETS.size)
        assertEquals(41_697_136L, TILAWA_V6_LITE_TOTAL_BYTES)
        assertEquals(TILAWA_V6_LITE_TOTAL_BYTES, TILAWA_V6_LITE_ASSETS.sumOf { it.expectedBytes })
    }

    @Test
    fun tokenizeAyahs_assignsOneBasedWordNumberInAyah() {
        val fatiha = sampleAyahs.filter { it.surahId == 1 && it.numberInSurah == 1 }
        val words = TasmeeEngine.tokenizeAyahs(fatiha)
        assertEquals(4, words.size)
        assertEquals(listOf(1, 2, 3, 4), words.map { it.wordNumberInAyah })
        assertTrue(words.last().isLastWordOfAyah)
    }

    @Test
    fun pcm16LeToFloatArray_normalizesLittleEndianSamplesIntoUnitRange() {
        // 0, +16384 (~+0.5f), -32768 (-1.0f), +32767 (~+0.99997f)
        val pcm = byteArrayOf(
            0x00, 0x00,
            0x00, 0x40,
            0x00, 0x80.toByte(),
            0xFF.toByte(), 0x7F
        )
        val floats = TasmeeAudioRecorder.pcm16LeToFloatArray(pcm)
        assertEquals(4, floats.size)
        assertEquals(0f, floats[0], 1e-5f)
        assertEquals(0.5f, floats[1], 1e-4f)
        assertEquals(-1.0f, floats[2], 1e-5f)
        assertTrue(floats[3] in 0.999f..1.0f)
        // Odd byte length truncates safely to full samples
        val odd = TasmeeAudioRecorder.pcm16LeToFloatArray(byteArrayOf(0x00, 0x40, 0x7F))
        assertEquals(1, odd.size)
        assertEquals(0.5f, odd[0], 1e-4f)
    }

    @Test
    fun downsamplePcm16Mono_resamples48kAnd44kTo16k() {
        val pcm48k = ByteArray(48_000 * 2) // 1 second at 48 kHz mono 16-bit
        val outFrom48 = TasmeeAudioRecorder.downsamplePcm16Mono(pcm48k, srcSampleRate = 48_000, dstSampleRate = 16_000)
        assertEquals(16_000 * 2, outFrom48.size)

        val pcm44k = ByteArray(44_100 * 2) // 1 second at 44.1 kHz mono 16-bit
        val outFrom44 = TasmeeAudioRecorder.downsamplePcm16Mono(pcm44k, srcSampleRate = 44_100, dstSampleRate = 16_000)
        assertEquals(16_000 * 2, outFrom44.size)

        val pcm16k = ByteArray(16_000 * 2)
        val same = TasmeeAudioRecorder.downsamplePcm16Mono(pcm16k, srcSampleRate = 16_000, dstSampleRate = 16_000)
        assertEquals(pcm16k.size, same.size)
    }

    @Test
    fun wordsMatch_handlesMuqattaatAndMultiOmittedDaggerAlefsAndUthmaniForms() {
        assertTrue(TasmeeEngine.wordsMatch("أولئك", "أُو۟لَٰٓئِكَ"))
        assertTrue(TasmeeEngine.wordsMatch("هؤلاء", "هَٰؤُلَآءِ"))
        assertTrue(TasmeeEngine.wordsMatch("السماوات", "ٱلسَّمَٰوَٰتِ"))
        assertTrue(TasmeeEngine.wordsMatch("الصلاة", "ٱلصَّلَوٰةَ"))
        assertTrue(TasmeeEngine.wordsMatch("المتقين", "لِّلْمُتَّقِينَ").not())
        assertTrue(TasmeeEngine.wordsMatch("يؤمنون", "يُؤْمِنُونَ"))
        assertTrue(TasmeeEngine.wordsMatch("وبالآخرة", "وَبِٱلْءَاخِرَةِ"))

        // Muqatta'at opening Al-Baqarah 2:1 ("ألف لام ميم" -> "الٓمٓ")
        val baqarahStart = listOf(ayah(2, "سُورَةُ البَقَرَةِ", 1, "الٓمٓ", 2))
        val words = TasmeeEngine.tokenizeAyahs(baqarahStart)
        val result = TasmeeEngine.processTranscriptChunk(
            words = words,
            startWordIndex = 0,
            spokenTranscript = "ألف لام ميم",
            allAyahs = baqarahStart
        )
        assertEquals(null, result.mistake)
        assertTrue(result.completed)
    }

    @Test
    fun processTranscriptChunk_skipsMultiWordOverlapFromChunks() {
        val fatiha2 = listOf(ayah(1, "سُورَةُ ٱلْفَاتِحَةِ", 2, "ٱلْحَمْدُ لِلَّهِ رَبِّ ٱلْعَٰلَمِينَ", 1))
        val words = TasmeeEngine.tokenizeAyahs(fatiha2)

        val chunk1 = TasmeeEngine.processTranscriptChunk(
            words = words,
            startWordIndex = 0,
            spokenTranscript = "الحمد لله رب",
            allAyahs = fatiha2
        )
        assertEquals(3, chunk1.nextWordIndex)
        assertEquals(null, chunk1.mistake)

        // Chunk 2 repeats the previous 2 words ("لله رب") before finishing ("العالمين")
        val chunk2 = TasmeeEngine.processTranscriptChunk(
            words = chunk1.updatedWords,
            startWordIndex = chunk1.nextWordIndex,
            spokenTranscript = "لله رب العالمين",
            allAyahs = fatiha2
        )
        assertEquals(null, chunk2.mistake)
        assertTrue(chunk2.completed)
    }
}
