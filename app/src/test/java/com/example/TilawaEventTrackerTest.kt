package com.example

import com.example.data.model.Ayah
import com.example.data.model.normalizeArabicForSearch
import com.example.tasmee.TILAWA_V6_LITE_ASSETS
import com.example.tasmee.TILAWA_V6_LITE_TOTAL_BYTES
import com.example.tasmee.TasmeeEngine
import com.example.tasmee.TasmeeErrorType
import com.example.tasmee.TasmeeSensitivity
import com.example.tasmee.TasmeeWord
import com.example.tasmee.TasmeeWordStatus
import com.example.tasmee.TilawaEventTracker
import com.example.tasmee.TrackingStatus
import dev.tilawa.TilawaEvent
import dev.tilawa.WordRef
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TilawaEventTrackerTest {

    private fun ayah(
        surahId: Int,
        surahName: String,
        num: Int,
        text: String,
        page: Int = 1
    ): Ayah = Ayah(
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

    private val fatihaAyahs = listOf(
        ayah(1, "سُورَةُ ٱلْفَاتِحَةِ", 1, "بِسْمِ ٱللَّهِ ٱلرَّحْمَٰنِ ٱلرَّحِيمِ", 1),
        ayah(1, "سُورَةُ ٱلْفَاتِحَةِ", 2, "ٱلْحَمْدُ لِلَّهِ رَبِّ ٱلْعَٰلَمِينَ", 1),
        ayah(1, "سُورَةُ ٱلْفَاتِحَةِ", 3, "ٱلرَّحْمَٰنِ ٱلرَّحِيمِ", 1),
        ayah(37, "سُورَةُ الصَّافَّاتِ", 182, "وَٱلْحَمْدُ لِلَّهِ رَبِّ ٱلْعَٰلَمِينَ", 452)
    )

    private fun candidate(
        word: WordRef,
        spanStart: WordRef = word,
        spanEnd: WordRef = word,
        confidence: Double = 0.92
    ): TilawaEvent.Candidate = TilawaEvent.Candidate(
        word = word,
        spanStart = spanStart,
        spanEnd = spanEnd,
        confidence = confidence,
        cost = 0.1,
        per = 0.05,
        prefix = ""
    )

    private fun posEvent(
        state: String,
        expected: WordRef? = null,
        observed: List<TilawaEvent.Candidate> = emptyList(),
        relocated: Pair<WordRef, WordRef>? = null,
        withdrawn: List<WordRef> = emptyList(),
        timeMs: Long = 100L
    ): TilawaEvent.Position = TilawaEvent.Position(
        timeMs = timeMs,
        referenceVersion = "ref-v6-45",
        state = state,
        expected = expected,
        observed = observed,
        hold = null,
        relocated = relocated,
        spanHold = false,
        withdrawn = withdrawn,
        hypotheses = emptyList(),
        json = "{}"
    )

    private fun checkerEvent(
        id: String,
        state: String,
        errorClass: String,
        location: WordRef,
        observed: String? = null,
        confidence: Double = 0.90,
        timeMs: Long = 200L
    ): TilawaEvent.Checker = TilawaEvent.Checker(
        id = id,
        timeMs = timeMs,
        state = state,
        errorClass = errorClass,
        location = location,
        expected = null,
        observed = observed,
        confidence = confidence,
        occurrence = 1,
        due = state == "confirmed",
        json = "{}"
    )

    private fun seedFatiha1(): List<TasmeeWord> =
        TasmeeEngine.tokenizeAyahs(fatihaAyahs.filter { it.surahId == 1 && it.numberInSurah == 1 })

    private fun seedFatiha1to3(): List<TasmeeWord> =
        TasmeeEngine.tokenizeAyahs(fatihaAyahs.filter { it.surahId == 1 })

    @Test
    fun correctRecitation_advancesWordByWordAndCompletes() {
        val tracker = TilawaEventTracker(fatihaAyahs)
        var words = seedFatiha1()
        var idx = 0
        tracker.reset(words, idx)

        for (w in 1..4) {
            val nextExpected = if (w < 4) WordRef(1, 1, w + 1) else null
            val update = tracker.processEvent(
                posEvent(
                    state = "locked",
                    expected = nextExpected,
                    observed = listOf(candidate(WordRef(1, 1, w)))
                ),
                currentWords = words,
                currentWordIndex = idx,
                isAutoBlankUnseeded = false
            )
            assertNotNull(update)
            words = update!!.words
            idx = update.currentWordIndex
            if (w < 4) {
                assertFalse(update.completed)
                assertEquals(TasmeeWordStatus.MATCHED, words[w - 1].status)
                assertEquals(TasmeeWordStatus.CURRENT, words[w].status)
            } else {
                assertTrue(update.completed)
                assertEquals(TrackingStatus.COMPLETED, update.trackingStatus)
                assertTrue(words.all { it.status == TasmeeWordStatus.MATCHED })
            }
        }
    }

    @Test
    fun wrongWord_confirmed_freezesImmediatelyWithArabicLabelAndMutashabihat() {
        val tracker = TilawaEventTracker(fatihaAyahs)
        val words = seedFatiha1to3()
        tracker.reset(words, 0)

        // Al-Fatiha 1:2 word 1 ("ٱلْحَمْدُ") has a curated mutashabiha entry with As-Saffat 37:182.
        val update = tracker.processEvent(
            checkerEvent(
                id = "err_wrong_1",
                state = "confirmed",
                errorClass = "wrong_word",
                location = WordRef(1, 2, 1),
                observed = "a l m u l k", // Raw IPA/phoneme text must NOT leak to UI
                confidence = 0.88
            ),
            currentWords = words,
            currentWordIndex = 4,
            isAutoBlankUnseeded = false
        )
        assertNotNull(update)
        assertTrue(update!!.shouldFreezeAndStop)
        assertEquals(TrackingStatus.PAUSED_ON_MISTAKE, update.trackingStatus)
        assertEquals(TasmeeWordStatus.MISTAKE, update.words[4].status)
        val mistake = update.mistake!!
        assertEquals(TasmeeErrorType.WRONG_WORD, mistake.errorType)
        assertEquals("ٱلْحَمْدُ", mistake.expectedWord)
        assertEquals("كلمة مختلفة عن الموضع المتوقع", mistake.heardWord)
        assertTrue("Expected mutashabihat link for Al-Fatiha 1:2", mistake.mutashabihatCount >= 2)
    }

    @Test
    fun omittedWord_confirmed_freezesWithOmittedArabicCopy() {
        val tracker = TilawaEventTracker(fatihaAyahs)
        val words = seedFatiha1()
        tracker.reset(words, 0)

        val update = tracker.processEvent(
            checkerEvent(
                id = "err_omit_1",
                state = "confirmed",
                errorClass = "omitted_word",
                location = WordRef(1, 1, 2),
                confidence = 0.91
            ),
            currentWords = words,
            currentWordIndex = 1,
            isAutoBlankUnseeded = false
        )
        assertNotNull(update)
        assertTrue(update!!.shouldFreezeAndStop)
        assertEquals(TasmeeErrorType.OMITTED_WORD, update.mistake!!.errorType)
        assertEquals("لم تُقرأ هذه الكلمة", update.mistake.heardWord)
        assertEquals(TasmeeWordStatus.MISTAKE, update.words[1].status)
    }

    @Test
    fun skippedPassage_checkerAndLongForwardRelocation_bothFreezeSession() {
        val tracker = TilawaEventTracker(fatihaAyahs)
        val words = seedFatiha1to3()
        tracker.reset(words, 0)

        val checkerSkip = tracker.processEvent(
            checkerEvent(
                id = "err_skip_1",
                state = "confirmed",
                errorClass = "skipped_passage",
                location = WordRef(1, 1, 3),
                confidence = 0.86
            ),
            currentWords = words,
            currentWordIndex = 2,
            isAutoBlankUnseeded = false
        )
        assertNotNull(checkerSkip)
        assertTrue(checkerSkip!!.shouldFreezeAndStop)
        assertEquals(TasmeeErrorType.SKIPPED_PASSAGE, checkerSkip.mistake!!.errorType)
        assertEquals("تم تجاوز آيات أو كلمات", checkerSkip.mistake.heardWord)

        // Now test forward relocation skipping 4 words (>= 3 skipped -> SKIPPED_PASSAGE)
        val tracker2 = TilawaEventTracker(fatihaAyahs)
        tracker2.reset(words, 0)
        val jumpUpdate = tracker2.processEvent(
            posEvent(
                state = "locked",
                expected = WordRef(1, 2, 3),
                observed = listOf(candidate(WordRef(1, 2, 2), confidence = 0.9)),
                relocated = WordRef(1, 1, 1) to WordRef(1, 2, 2)
            ),
            currentWords = words,
            currentWordIndex = 0,
            isAutoBlankUnseeded = false
        )
        assertNotNull(jumpUpdate)
        assertTrue(jumpUpdate!!.shouldFreezeAndStop)
        assertEquals(TasmeeErrorType.SKIPPED_PASSAGE, jumpUpdate.mistake!!.errorType)
        assertEquals(1, jumpUpdate.currentWordIndex)
        assertEquals(TasmeeWordStatus.MISTAKE, jumpUpdate.words[1].status)
    }

    @Test
    fun addedWord_confirmed_freezesWithAddedWordLabel() {
        val tracker = TilawaEventTracker(fatihaAyahs)
        val words = seedFatiha1()
        tracker.reset(words, 0)

        val update = tracker.processEvent(
            checkerEvent(
                id = "err_add_1",
                state = "confirmed",
                errorClass = "added_word",
                location = WordRef(1, 1, 3),
                observed = "extra_phoneme",
                confidence = 0.85
            ),
            currentWords = words,
            currentWordIndex = 2,
            isAutoBlankUnseeded = false
        )
        assertNotNull(update)
        assertTrue(update!!.shouldFreezeAndStop)
        assertEquals(TasmeeErrorType.ADDED_WORD, update.mistake!!.errorType)
        assertEquals("كلمة إضافية ليست في الآية", update.mistake.heardWord)
    }

    @Test
    fun repeatedWord_allowsSingleSelfCorrectionAndAlertsOnRepeatedLoop() {
        val tracker = TilawaEventTracker(fatihaAyahs)
        val words = seedFatiha1()
        tracker.reset(words, 0)

        // First backward repeat -> smoothly re-syncs without freezing
        val firstRepeat = tracker.processEvent(
            posEvent(
                state = "locked",
                expected = WordRef(1, 1, 2),
                observed = listOf(candidate(WordRef(1, 1, 1))),
                relocated = WordRef(1, 1, 3) to WordRef(1, 1, 1)
            ),
            currentWords = words,
            currentWordIndex = 2,
            isAutoBlankUnseeded = false
        )
        assertNotNull(firstRepeat)
        assertFalse(firstRepeat!!.shouldFreezeAndStop)
        assertNull(firstRepeat.mistake)
        assertEquals(0, firstRepeat.currentWordIndex)

        // Second backward repeat on the same word -> raises REPEATED_WORD and freezes
        val secondRepeat = tracker.processEvent(
            posEvent(
                state = "locked",
                expected = WordRef(1, 1, 2),
                observed = listOf(candidate(WordRef(1, 1, 1))),
                relocated = WordRef(1, 1, 2) to WordRef(1, 1, 1)
            ),
            currentWords = firstRepeat.words,
            currentWordIndex = 1,
            isAutoBlankUnseeded = false
        )
        assertNotNull(secondRepeat)
        assertTrue(secondRepeat!!.shouldFreezeAndStop)
        assertEquals(TasmeeErrorType.REPEATED_WORD, secondRepeat.mistake!!.errorType)
        assertEquals(TasmeeWordStatus.MISTAKE, secondRepeat.words[0].status)
    }

    @Test
    fun wrongSequence_shortForwardJump_raisesWrongSequence() {
        val tracker = TilawaEventTracker(fatihaAyahs)
        val words = seedFatiha1()
        tracker.reset(words, 0)

        val update = tracker.processEvent(
            posEvent(
                state = "locked",
                expected = WordRef(1, 1, 4),
                observed = listOf(candidate(WordRef(1, 1, 3), confidence = 0.88)),
                relocated = WordRef(1, 1, 1) to WordRef(1, 1, 3)
            ),
            currentWords = words,
            currentWordIndex = 0,
            isAutoBlankUnseeded = false
        )
        assertNotNull(update)
        assertTrue(update!!.shouldFreezeAndStop)
        assertEquals(TasmeeErrorType.WRONG_SEQUENCE, update.mistake!!.errorType)
        assertEquals(words[1].displayText, update.mistake.expectedWord)
        assertEquals(words[2].displayText, update.mistake.heardWord)
    }

    @Test
    fun pausesAcquiringAmbiguousLost_preservePositionWithoutFalseErrors() {
        val tracker = TilawaEventTracker(fatihaAyahs)
        val words = seedFatiha1()
        tracker.reset(words, 1)

        val acq = tracker.processEvent(posEvent("acquiring"), words, 1, false)!!
        assertEquals(TrackingStatus.LISTENING_ACQUIRING, acq.trackingStatus)
        assertEquals(1, acq.currentWordIndex)
        assertNull(acq.mistake)

        val amb = tracker.processEvent(posEvent("ambiguous"), words, 1, false)!!
        assertEquals(TrackingStatus.AMBIGUOUS, amb.trackingStatus)
        assertEquals(1, amb.currentWordIndex)
        assertNull(amb.mistake)

        val lost = tracker.processEvent(posEvent("lost"), words, 1, false)!!
        assertEquals(TrackingStatus.LOST, lost.trackingStatus)
        assertEquals(1, lost.currentWordIndex)
        assertFalse(lost.shouldFreezeAndStop)
    }

    @Test
    fun confidenceGating_suspectedPausesSoftly_lowConfidenceConfirmedIgnored_resolvedClears() {
        val tracker = TilawaEventTracker(fatihaAyahs, sensitivity = TasmeeSensitivity.BALANCED)
        val words = seedFatiha1()
        tracker.reset(words, 0)

        val suspected = tracker.processEvent(
            checkerEvent("c1", "suspected", "wrong_word", WordRef(1, 1, 2), confidence = 0.70),
            words,
            1,
            false
        )!!
        assertFalse(suspected.shouldFreezeAndStop)
        assertEquals(TrackingStatus.VERIFYING_SUSPECTED, suspected.trackingStatus)
        assertEquals(TasmeeWordStatus.SUSPECTED, suspected.words[1].status)

        val resolved = tracker.processEvent(
            checkerEvent("c1", "resolved", "wrong_word", WordRef(1, 1, 2), confidence = 0.75),
            suspected.words,
            1,
            false
        )!!
        assertEquals(TasmeeWordStatus.MATCHED, resolved.words[1].status)
        assertEquals(TrackingStatus.TRACKING_LOCKED, resolved.trackingStatus)

        // Low-confidence confirmed (< 0.60 BALANCED threshold) must NOT interrupt recitation.
        val lowConfirmed = tracker.processEvent(
            checkerEvent("c2", "confirmed", "wrong_word", WordRef(1, 1, 3), confidence = 0.42),
            resolved.words,
            2,
            false
        )!!
        assertFalse(lowConfirmed.shouldFreezeAndStop)
        assertNull(lowConfirmed.mistake)
    }

    @Test
    fun withdrawnFinalWord_revertsMatchedStatusAndPreventsPrematureCompletion() {
        val tracker = TilawaEventTracker(fatihaAyahs)
        var words = seedFatiha1()
        tracker.reset(words, 0)

        // Match words 1..4 via observed span
        val matchedAll = tracker.processEvent(
            posEvent(
                state = "locked",
                expected = WordRef(1, 1, 4),
                observed = listOf(candidate(WordRef(1, 1, 4), WordRef(1, 1, 1), WordRef(1, 1, 4)))
            ),
            words,
            0,
            false
        )!!
        words = matchedAll.words
        assertEquals(TasmeeWordStatus.MATCHED, words[3].status)

        // Now withdraw word 4 with expected = null -> must NOT mark session completed!
        val withdrawn = tracker.processEvent(
            posEvent(
                state = "locked",
                expected = null,
                withdrawn = listOf(WordRef(1, 1, 4))
            ),
            words,
            3,
            false
        )!!
        assertEquals(TasmeeWordStatus.HIDDEN, withdrawn.words[3].status)
        assertFalse(withdrawn.completed)
    }

    @Test
    fun autoBlank_emitsAutoLockRequestOnFirstConfidentLock() {
        val tracker = TilawaEventTracker(fatihaAyahs)
        val update = tracker.processEvent(
            posEvent(
                state = "locked",
                expected = WordRef(1, 2, 2),
                observed = listOf(candidate(WordRef(1, 2, 1)))
            ),
            currentWords = emptyList(),
            currentWordIndex = 0,
            isAutoBlankUnseeded = true
        )
        assertNotNull(update)
        val lock = update!!.autoLockMatch!!
        assertEquals(1, lock.surahId)
        assertEquals(2, lock.ayahNumber)
        assertEquals(1, lock.wordNumber)
    }

    @Test
    fun tajweedHints_respectsToggleAndNeverFreezesSession() {
        val words = seedFatiha1()

        val disabledTracker = TilawaEventTracker(fatihaAyahs, enableTajweedHints = false)
        disabledTracker.reset(words, 0)
        assertNull(
            disabledTracker.processEvent(
                checkerEvent("t1", "confirmed", "ghunna", WordRef(1, 1, 3), confidence = 0.9),
                words,
                2,
                false
            )
        )

        val enabledTracker = TilawaEventTracker(fatihaAyahs, enableTajweedHints = true)
        enabledTracker.reset(words, 0)
        val hintUpdate = enabledTracker.processEvent(
            checkerEvent("t1", "confirmed", "ghunna", WordRef(1, 1, 3), confidence = 0.9),
            words,
            2,
            false
        )
        assertNotNull(hintUpdate)
        assertFalse(hintUpdate!!.shouldFreezeAndStop)
        assertNull(hintUpdate.mistake)
        assertEquals("غُنّة", hintUpdate.pronunciationHint!!.detailAr)
    }

    @Test
    fun multiAyahProgression_staysSynchronizedWithoutDrift() {
        val tracker = TilawaEventTracker(fatihaAyahs)
        var words = seedFatiha1to3() // 4 + 4 + 2 = 10 words
        assertEquals(10, words.size)
        var idx = 0
        tracker.reset(words, idx)

        val refs = words.map { WordRef(it.surahId, it.ayahNumber, it.wordNumberInAyah) }
        for (i in refs.indices) {
            val nextRef = refs.getOrNull(i + 1)
            val update = tracker.processEvent(
                posEvent("locked", expected = nextRef, observed = listOf(candidate(refs[i]))),
                words,
                idx,
                false
            )!!
            words = update.words
            idx = update.currentWordIndex
            assertEquals(TasmeeWordStatus.MATCHED, words[i].status)
            if (i == refs.lastIndex) {
                assertTrue(update.completed)
            } else {
                assertFalse(update.completed)
                assertEquals(i + 1, idx)
            }
        }
    }

    @Test
    fun sensitivityPresets_enforceDistinctConfidenceThresholdsAndDelays() {
        assertTrue(TasmeeSensitivity.STRICT.minConfidence < TasmeeSensitivity.BALANCED.minConfidence)
        assertTrue(TasmeeSensitivity.BALANCED.minConfidence < TasmeeSensitivity.RELAXED.minConfidence)
        assertTrue(TasmeeSensitivity.STRICT.confirmDelayMs < TasmeeSensitivity.BALANCED.confirmDelayMs)
        assertTrue(TasmeeSensitivity.BALANCED.confirmDelayMs < TasmeeSensitivity.RELAXED.confirmDelayMs)

        // Confidence 0.60 triggers in BALANCED (0.56) but NOT in RELAXED (0.68)
        val words = seedFatiha1()
        val balanced = TilawaEventTracker(fatihaAyahs, sensitivity = TasmeeSensitivity.BALANCED)
        balanced.reset(words, 0)
        assertTrue(
            balanced.processEvent(
                checkerEvent("s1", "confirmed", "wrong_word", WordRef(1, 1, 2), confidence = 0.60),
                words, 1, false
            )!!.shouldFreezeAndStop
        )

        val relaxed = TilawaEventTracker(fatihaAyahs, sensitivity = TasmeeSensitivity.RELAXED)
        relaxed.reset(words, 0)
        assertFalse(
            relaxed.processEvent(
                checkerEvent("s1", "confirmed", "wrong_word", WordRef(1, 1, 2), confidence = 0.60),
                words, 1, false
            )!!.shouldFreezeAndStop
        )
    }

    @Test
    fun letterMistake_consonantAndVowelChanges_freezeImmediatelyAsMemorizationErrors() {
        val tracker = TilawaEventTracker(fatihaAyahs, sensitivity = TasmeeSensitivity.BALANCED)
        val words = seedFatiha1()
        tracker.reset(words, 0)

        val update = tracker.processEvent(
            checkerEvent("l1", "confirmed", "consonant_qaf_kaf", WordRef(1, 1, 3), confidence = 0.72),
            words, 2, false
        )!!
        assertTrue(update.shouldFreezeAndStop)
        assertEquals(TasmeeErrorType.LETTER_MISTAKE, update.mistake!!.errorType)
        assertEquals("تبديل حرف / تشكيل", update.mistake.errorType.labelAr)
        assertEquals("نطق مختلف في حرف أو حركة داخل الكلمة", update.mistake.heardWord)
        assertEquals(TasmeeWordStatus.MISTAKE, update.words[2].status)
    }

    @Test
    fun highConfidenceSuspected_freezesImmediatelyWithoutWaitingForConfirmDelay() {
        val tracker = TilawaEventTracker(fatihaAyahs, sensitivity = TasmeeSensitivity.BALANCED)
        val words = seedFatiha1()
        tracker.reset(words, 0)

        val suspected = tracker.processEvent(
            checkerEvent("fast1", "suspected", "wrong_word", WordRef(1, 1, 2), confidence = 0.82),
            words, 1, false
        )!!
        assertTrue(suspected.shouldFreezeAndStop)
        assertEquals(TrackingStatus.PAUSED_ON_MISTAKE, suspected.trackingStatus)
        assertEquals(TasmeeErrorType.WRONG_WORD, suspected.mistake!!.errorType)

        // Follow-up confirmed event with the same id must be deduplicated cleanly.
        val dup = tracker.processEvent(
            checkerEvent("fast1", "confirmed", "wrong_word", WordRef(1, 1, 2), confidence = 0.90),
            suspected.words, 1, false
        )
        assertNull(dup)
    }

    @Test
    fun continuousMode_doesNotStopAtSurahEndAndEmitsSurahJumpRef() {
        val tracker = TilawaEventTracker(fatihaAyahs)
        val words = seedFatiha1()
        tracker.reset(words, 0)

        // Match last word of passage in continuous mode -> must NOT mark completed
        val endOfPassage = tracker.processEvent(
            posEvent(
                state = "locked",
                expected = null,
                observed = listOf(candidate(WordRef(1, 1, 4), WordRef(1, 1, 1), WordRef(1, 1, 4)))
            ),
            currentWords = words,
            currentWordIndex = 0,
            isAutoBlankUnseeded = false,
            isContinuousAcrossSurahs = true
        )!!
        assertFalse(endOfPassage.completed)
        assertEquals(TrackingStatus.TRACKING_LOCKED, endOfPassage.trackingStatus)

        // Next word arrives in Surah 2 -> emits surahJumpRef instead of dropping it
        val nextSurahEvent = tracker.processEvent(
            posEvent(
                state = "locked",
                expected = WordRef(2, 1, 1),
                observed = listOf(candidate(WordRef(2, 1, 1)))
            ),
            currentWords = endOfPassage.words,
            currentWordIndex = endOfPassage.currentWordIndex,
            isAutoBlankUnseeded = false,
            isContinuousAcrossSurahs = true
        )!!
        assertNotNull(nextSurahEvent.surahJumpRef)
        assertEquals(WordRef(2, 1, 1), nextSurahEvent.surahJumpRef)
    }

    @Test
    fun fatihaBasmalahOpeningLock_onAyah2Word1_revealsAyah1WithoutSkipError() {
        val tracker = TilawaEventTracker(fatihaAyahs)
        val words = seedFatiha1to3()
        tracker.reset(words, 0)

        // When Tilawa absorbs Al-Fatiha's opening Basmalah and locks directly on 1:2:1
        val update = tracker.processEvent(
            posEvent(
                state = "locked",
                expected = WordRef(1, 2, 2),
                observed = listOf(candidate(WordRef(1, 2, 1)))
            ),
            currentWords = words,
            currentWordIndex = 0,
            isAutoBlankUnseeded = false,
            isContinuousAcrossSurahs = true
        )!!

        assertFalse(update.shouldFreezeAndStop)
        assertNull(update.mistake)
        // All words of 1:1 (Basmalah) and 1:2:1 must be marked MATCHED
        val ayah1Words = update.words.filter { it.ayahNumber == 1 }
        assertTrue(ayah1Words.all { it.status == TasmeeWordStatus.MATCHED })
        val ayah2Word1 = update.words.first { it.ayahNumber == 2 && it.wordNumberInAyah == 1 }
        assertEquals(TasmeeWordStatus.MATCHED, ayah2Word1.status)
        assertEquals(TrackingStatus.TRACKING_LOCKED, update.trackingStatus)
    }

    @Test
    fun skippedAyahWithoutRelocated_freezesImmediatelyWithSkippedPassageAlert() {
        val tracker = TilawaEventTracker(fatihaAyahs)
        val words = seedFatiha1to3()
        tracker.reset(words, 0)

        // Match 1:1 completely
        val afterAyah1 = tracker.processEvent(
            posEvent(
                state = "locked",
                expected = WordRef(1, 2, 1),
                observed = listOf(candidate(WordRef(1, 1, 4), WordRef(1, 1, 1), WordRef(1, 1, 4)))
            ),
            currentWords = words,
            currentWordIndex = 0,
            isAutoBlankUnseeded = false,
            isContinuousAcrossSurahs = true
        )!!
        assertFalse(afterAyah1.shouldFreezeAndStop)

        // Jump straight to 1:3:1 without relocated pair -> must freeze and alert user they skipped ayah 2
        val skipped = tracker.processEvent(
            posEvent(
                state = "locked",
                expected = WordRef(1, 3, 2),
                observed = listOf(candidate(WordRef(1, 3, 1)))
            ),
            currentWords = afterAyah1.words,
            currentWordIndex = afterAyah1.currentWordIndex,
            isAutoBlankUnseeded = false,
            isContinuousAcrossSurahs = true
        )!!

        assertTrue(skipped.shouldFreezeAndStop)
        assertEquals(TrackingStatus.PAUSED_ON_MISTAKE, skipped.trackingStatus)
        assertNotNull(skipped.mistake)
        assertEquals(TasmeeErrorType.SKIPPED_PASSAGE, skipped.mistake!!.errorType)
        assertTrue(skipped.mistake.errorDetailAr.contains("فوّتّ"))
    }

    @Test
    fun continuousMode_setsNextPassagePendingAndFreezesOnOutOfWindowSkip() {
        val tracker = TilawaEventTracker(fatihaAyahs)
        val words = seedFatiha1()
        tracker.reset(words, 0)

        // Finish 1:1 in continuous mode -> nextPassagePending must be true
        val endOfPassage = tracker.processEvent(
            posEvent(
                state = "locked",
                expected = null,
                observed = listOf(candidate(WordRef(1, 1, 4), WordRef(1, 1, 1), WordRef(1, 1, 4)))
            ),
            currentWords = words,
            currentWordIndex = 0,
            isAutoBlankUnseeded = false,
            isContinuousAcrossSurahs = true
        )!!
        assertFalse(endOfPassage.completed)
        assertTrue(endOfPassage.nextPassagePending)

        // Jumping to Surah 2 ayah 3 (skipping ayahs 1 & 2) must freeze instead of advancing
        val skippedOutOfWindow = tracker.processEvent(
            posEvent(
                state = "locked",
                expected = WordRef(2, 3, 1),
                observed = listOf(candidate(WordRef(2, 3, 1)))
            ),
            currentWords = endOfPassage.words,
            currentWordIndex = endOfPassage.currentWordIndex,
            isAutoBlankUnseeded = false,
            isContinuousAcrossSurahs = true
        )!!
        assertTrue(skippedOutOfWindow.shouldFreezeAndStop)
        assertNull(skippedOutOfWindow.surahJumpRef)
        assertEquals(TasmeeErrorType.SKIPPED_PASSAGE, skippedOutOfWindow.mistake!!.errorType)
    }

    @Test
    fun staleTrailingEventFromPreviousSurah_isIgnoredAfterSurahTransition() {
        val baqarahAyahs = listOf(
            ayah(2, "سُورَةُ البَقَرَةِ", 1, "الٓمٓ", 2),
            ayah(2, "سُورَةُ البَقَرَةِ", 2, "ذَٰلِكَ ٱلْكِتَٰبُ لَا رَيْبَ فِيهِ", 2)
        )
        val tracker = TilawaEventTracker(fatihaAyahs + baqarahAyahs)
        val baqarahWords = TasmeeEngine.tokenizeAyahs(baqarahAyahs)
        tracker.reset(baqarahWords, 0)

        val stale = tracker.processEvent(
            posEvent(
                state = "locked",
                expected = WordRef(1, 3, 2),
                observed = listOf(candidate(WordRef(1, 3, 1)))
            ),
            currentWords = baqarahWords,
            currentWordIndex = 0,
            isAutoBlankUnseeded = false,
            isContinuousAcrossSurahs = true
        )!!

        assertFalse(stale.shouldFreezeAndStop)
        assertNull(stale.mistake)
        assertNull(stale.surahJumpRef)
        assertEquals(0, stale.currentWordIndex)
        assertEquals(TrackingStatus.TRACKING_LOCKED, stale.trackingStatus)
    }

    @Test
    fun tilawaBundleSpecs_matchVerifiedSizes() {
        assertEquals(41_697_136L, TILAWA_V6_LITE_TOTAL_BYTES)
        assertEquals(3, TILAWA_V6_LITE_ASSETS.size)
    }
}
