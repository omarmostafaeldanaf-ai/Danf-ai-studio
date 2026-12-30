package com.example.tasmee

import com.example.data.model.Ayah
import com.example.data.model.toArabicDigits
import dev.tilawa.TilawaEvent
import dev.tilawa.WordRef

/**
 * Outcome emitted by [TilawaEventTracker] after processing a real Tilawa v6 event.
 */
data class TrackerUpdate(
    val words: List<TasmeeWord>,
    val currentWordIndex: Int,
    val detectedSurahId: Int? = null,
    val detectedSurahName: String? = null,
    val detectedStartAyah: Int? = null,
    val detectedPage: Int? = null,
    val activeJuz: Int? = null,
    val activeHizbQuarter: Int? = null,
    val showBasmalahBeforeFirstAyah: Boolean = false,
    val trackingStatus: TrackingStatus,
    val statusNoteAr: String,
    val newlyMatchedCount: Int = 0,
    val mistake: TasmeeMistakeInfo? = null,
    val pronunciationHint: TasmeePronunciationHint? = null,
    val shouldFreezeAndStop: Boolean = false,
    val completed: Boolean = false,
    val nextPassagePending: Boolean = false,
    val autoLockMatch: AutoLockRequest? = null,
    val surahJumpRef: WordRef? = null
)

data class AutoLockRequest(
    val surahId: Int,
    val ayahNumber: Int,
    val wordNumber: Int
)

/**
 * Pure-Kotlin state machine converting real [TilawaEvent.Position] and [TilawaEvent.Checker]
 * events into accurate word-by-word Quran highlighting and immediate memorization error alerts.
 *
 * Uses strict 1-based `(surah, ayah, word)` indexing matching `ref-v6-45.json`.
 * Never uses timers or simulated speaking speed to advance words.
 */
class TilawaEventTracker(
    private val allAyahs: List<Ayah>,
    private val sensitivity: TasmeeSensitivity = TasmeeSensitivity.BALANCED,
    private val enableTajweedHints: Boolean = false
) {
    private val wordIndexByRef = HashMap<Triple<Int, Int, Int>, Int>()
    private val openSuspectedById = HashMap<String, TasmeeWord>()
    private val reportedMistakeIds = HashSet<String>()
    private val repeatedHitsByWord = HashMap<Int, Int>()

    private var lastConfirmedRef: WordRef? = null
    private var maxReachedIndex: Int = -1
    private var lastExpectedIndex: Int = -1
    private var lastSkipAlertAtIndex: Int = -1

    fun reset(seedWords: List<TasmeeWord>, initialIndex: Int = 0) {
        wordIndexByRef.clear()
        seedWords.forEachIndexed { idx, w ->
            wordIndexByRef[Triple(w.surahId, w.ayahNumber, w.wordNumberInAyah)] = idx
        }
        openSuspectedById.clear()
        reportedMistakeIds.clear()
        repeatedHitsByWord.clear()
        lastConfirmedRef = null
        maxReachedIndex = initialIndex - 1
        lastExpectedIndex = initialIndex
        lastSkipAlertAtIndex = -1
    }

    fun indexOf(ref: WordRef): Int? =
        wordIndexByRef[Triple(ref.surah, ref.ayah, ref.word)]

    fun processEvent(
        event: TilawaEvent,
        currentWords: List<TasmeeWord>,
        currentWordIndex: Int,
        isAutoBlankUnseeded: Boolean,
        isContinuousAcrossSurahs: Boolean = false
    ): TrackerUpdate? = when (event) {
        is TilawaEvent.Position -> handlePosition(
            event = event,
            currentWords = currentWords,
            currentWordIndex = currentWordIndex,
            isAutoBlankUnseeded = isAutoBlankUnseeded,
            isContinuousAcrossSurahs = isContinuousAcrossSurahs
        )
        is TilawaEvent.Checker -> handleChecker(event, currentWords, currentWordIndex)
        is TilawaEvent.Capabilities -> null
        is TilawaEvent.Other -> null
    }

    private fun handlePosition(
        event: TilawaEvent.Position,
        currentWords: List<TasmeeWord>,
        currentWordIndex: Int,
        isAutoBlankUnseeded: Boolean,
        isContinuousAcrossSurahs: Boolean
    ): TrackerUpdate {
        val stateName = event.state
        val mutable = currentWords.toMutableList()
        var newlyMatched = 0
        var nextIndex = currentWordIndex

        // First handle any withdrawn tentative word positions so false advances never stick.
        if (event.withdrawn.isNotEmpty() && mutable.isNotEmpty()) {
            for (wRef in event.withdrawn) {
                val idx = indexOf(wRef) ?: continue
                if (idx in mutable.indices && mutable[idx].status == TasmeeWordStatus.MATCHED) {
                    mutable[idx] = mutable[idx].copy(status = TasmeeWordStatus.HIDDEN)
                }
            }
            maxReachedIndex = mutable.indexOfLast {
                it.status == TasmeeWordStatus.MATCHED || it.status == TasmeeWordStatus.REVEALED_BY_HINT
            }
        }

        // AUTO_BLANK mode: lock passage as soon as Tilawa achieves confident lock on a verse.
        if (isAutoBlankUnseeded && stateName == "locked") {
            val anchorRef = event.observed.firstOrNull()?.spanStart
                ?: event.observed.firstOrNull()?.word
                ?: event.expected
            if (anchorRef != null) {
                return TrackerUpdate(
                    words = mutable,
                    currentWordIndex = 0,
                    trackingStatus = TrackingStatus.TRACKING_LOCKED,
                    statusNoteAr = "تم التعرّف على الآية...",
                    autoLockMatch = AutoLockRequest(
                        surahId = anchorRef.surah,
                        ayahNumber = anchorRef.ayah,
                        wordNumber = anchorRef.word
                    )
                )
            }
        }

        if (mutable.isEmpty()) {
            val status = when (stateName) {
                "ambiguous" -> TrackingStatus.AMBIGUOUS
                "lost" -> TrackingStatus.LOST
                else -> TrackingStatus.LISTENING_ACQUIRING
            }
            val note = when (status) {
                TrackingStatus.AMBIGUOUS -> "أكمل جملة أطول لتحديد السورة بدقة..."
                TrackingStatus.LOST -> "أعد التلاوة بصوت واضح لتحديد الموضع..."
                else -> "جارٍ الاستماع وتحديد الآية..."
            }
            return TrackerUpdate(
                words = mutable,
                currentWordIndex = 0,
                trackingStatus = status,
                statusNoteAr = note
            )
        }

        when (stateName) {
            "acquiring" -> {
                return TrackerUpdate(
                    words = mutable,
                    currentWordIndex = nextIndex,
                    trackingStatus = TrackingStatus.LISTENING_ACQUIRING,
                    statusNoteAr = "جارٍ تثبيت موضع التلاوة..."
                )
            }
            "ambiguous" -> {
                return TrackerUpdate(
                    words = mutable,
                    currentWordIndex = nextIndex,
                    trackingStatus = TrackingStatus.AMBIGUOUS,
                    statusNoteAr = "موضع متشابه — واصل القراءة لتأكيد الآية..."
                )
            }
            "lost" -> {
                return TrackerUpdate(
                    words = mutable,
                    currentWordIndex = nextIndex,
                    trackingStatus = TrackingStatus.LOST,
                    statusNoteAr = "توقف التتبع مؤقتاً — اقرأ من موضعك الحالي بوضوح..."
                )
            }
            "locked", "pass" -> {
                val topCandidate = event.observed.firstOrNull()
                val rawAnchorRef = topCandidate?.spanStart
                    ?: topCandidate?.word
                    ?: event.expected

                // Ignore stale trailing events from a previous Surah after continuous transition.
                val firstLoadedWord = mutable.firstOrNull()
                if (rawAnchorRef != null && firstLoadedWord != null &&
                    rawAnchorRef.surah < firstLoadedWord.surahId &&
                    indexOf(rawAnchorRef) == null
                ) {
                    return TrackerUpdate(
                        words = mutable,
                        currentWordIndex = currentWordIndex,
                        trackingStatus = TrackingStatus.TRACKING_LOCKED,
                        statusNoteAr = "جارٍ المتابعة..."
                    )
                }

                // Continuous mode: seamlessly follow the reciter ONLY to the immediately next ayah/Surah;
                // freeze and alert if the reciter skipped unread ayahs or whole Surahs.
                if (isContinuousAcrossSurahs && rawAnchorRef != null && indexOf(rawAnchorRef) == null) {
                    val lastLoadedWord = mutable.lastOrNull()
                    val isDifferentSurah = lastLoadedWord != null && rawAnchorRef.surah > lastLoadedWord.surahId
                    val isAheadInSameSurah = lastLoadedWord != null &&
                        rawAnchorRef.surah == lastLoadedWord.surahId &&
                        rawAnchorRef.ayah > lastLoadedWord.ayahNumber
                    if (isDifferentSurah || isAheadInSameSurah) {
                        val finishedCurrentWindow = maxReachedIndex >= (mutable.lastIndex - 1).coerceAtLeast(0)
                        val isImmediateNextAyah = lastLoadedWord != null && (
                            (rawAnchorRef.surah == lastLoadedWord.surahId &&
                                rawAnchorRef.ayah == lastLoadedWord.ayahNumber + 1) ||
                                (rawAnchorRef.surah == lastLoadedWord.surahId + 1 &&
                                    rawAnchorRef.ayah == 1)
                            )
                        val jumpConfidence = topCandidate?.confidence?.toFloat() ?: 0.8f
                        if (finishedCurrentWindow && isImmediateNextAyah) {
                            return TrackerUpdate(
                                words = mutable,
                                currentWordIndex = currentWordIndex,
                                trackingStatus = TrackingStatus.TRACKING_LOCKED,
                                statusNoteAr = "انتقال تلقائي للسورة التالية...",
                                surahJumpRef = rawAnchorRef
                            )
                        }
                        if (jumpConfidence >= sensitivity.minConfidence * 0.85f) {
                            val skippedIdx = (maxReachedIndex + 1).coerceIn(0, mutable.lastIndex)
                            val skippedWord = mutable[skippedIdx]
                            val jumpKey = "skip_out_${skippedWord.surahId}_${skippedWord.ayahNumber}_${rawAnchorRef.surah}_${rawAnchorRef.ayah}"
                            if (reportedMistakeIds.add(jumpKey)) {
                                mutable[skippedIdx] = skippedWord.copy(status = TasmeeWordStatus.MISTAKE)
                                val detail = if (isDifferentSurah) {
                                    "فوّتّ آيات من ${skippedWord.surahName} — انتقلت إلى سورة أخرى قبل إتمامها"
                                } else {
                                    "فوّتّ آيات (توقفت عند آية ${skippedWord.ayahNumber.toArabicDigits()} وانتقلت إلى آية ${rawAnchorRef.ayah.toArabicDigits()})"
                                }
                                val mistake = buildMistakeInfo(
                                    id = jumpKey,
                                    word = skippedWord,
                                    errorType = TasmeeErrorType.SKIPPED_PASSAGE,
                                    errorDetailAr = detail,
                                    heardWord = "تم تجاوز آيات لم تُتْلَ",
                                    confidence = jumpConfidence
                                )
                                return TrackerUpdate(
                                    words = mutable,
                                    currentWordIndex = skippedIdx,
                                    detectedPage = skippedWord.page,
                                    trackingStatus = TrackingStatus.PAUSED_ON_MISTAKE,
                                    statusNoteAr = detail,
                                    mistake = mistake,
                                    shouldFreezeAndStop = true
                                )
                            }
                        }
                    }
                }

                // Determine exact word span from observed candidate + expected pointer
                val observedStartIdx = topCandidate?.spanStart?.let(::indexOf)
                    ?: topCandidate?.word?.let(::indexOf)
                val observedEndIdx = topCandidate?.spanEnd?.let(::indexOf)
                    ?: topCandidate?.word?.let(::indexOf)
                val expectedIdx = event.expected?.let(::indexOf)

                // Check relocation events (backward repetition or forward jump)
                val relocated = event.relocated
                if (relocated != null) {
                    val fromIdx = indexOf(relocated.first)
                    val toIdx = indexOf(relocated.second)
                    if (fromIdx != null && toIdx != null) {
                        if (toIdx < fromIdx) {
                            // Reciter moved backward to repeat previously recited words.
                            val repCount = (repeatedHitsByWord[toIdx] ?: 0) + 1
                            repeatedHitsByWord[toIdx] = repCount
                            // Clear tentative active pointer and smoothly re-sync to where the reciter is.
                            nextIndex = toIdx
                            markCurrentPointer(mutable, nextIndex)
                            lastExpectedIndex = nextIndex
                            val targetWord = mutable[toIdx]
                            // If repeated more than once consecutively (beyond a natural single self-correction), notify.
                            if (repCount >= 2 && reportedMistakeIds.add("rep_${targetWord.surahId}_${targetWord.ayahNumber}_${targetWord.wordNumberInAyah}")) {
                                mutable[toIdx] = targetWord.copy(status = TasmeeWordStatus.MISTAKE)
                                val mistake = buildMistakeInfo(
                                    id = "rep_${targetWord.surahId}_${targetWord.ayahNumber}_${targetWord.wordNumberInAyah}",
                                    word = targetWord,
                                    errorType = TasmeeErrorType.REPEATED_WORD,
                                    errorDetailAr = "تم تكرار هذه الكلمة أكثر من مرة",
                                    heardWord = targetWord.displayText,
                                    confidence = 0.85f
                                )
                                return TrackerUpdate(
                                    words = mutable,
                                    currentWordIndex = toIdx,
                                    detectedPage = targetWord.page,
                                    trackingStatus = TrackingStatus.PAUSED_ON_MISTAKE,
                                    statusNoteAr = "تكرار كلمة",
                                    mistake = mistake,
                                    shouldFreezeAndStop = true
                                )
                            }
                            return TrackerUpdate(
                                words = mutable,
                                currentWordIndex = nextIndex,
                                detectedPage = targetWord.page,
                                trackingStatus = TrackingStatus.TRACKING_LOCKED,
                                statusNoteAr = "إعادة قراءة كلمة — تمت المزامنة تلقائياً"
                            )
                        } else if (toIdx > fromIdx + 1) {
                            // Forward jump across words (out of sequence / skipped words)
                            val skippedIdx = fromIdx + 1
                            val skippedWord = mutable.getOrNull(skippedIdx)
                            val jumpKey = "seq_${fromIdx}_${toIdx}"
                            val jumpConfidence = topCandidate?.confidence?.toFloat() ?: 0.8f
                            if (skippedWord != null &&
                                lastSkipAlertAtIndex != fromIdx &&
                                jumpConfidence >= sensitivity.minConfidence &&
                                reportedMistakeIds.add(jumpKey)
                            ) {
                                lastSkipAlertAtIndex = fromIdx
                                val skippedSlice = mutable.subList(skippedIdx, toIdx)
                                val skippedCount = toIdx - fromIdx - 1
                                val crossesAyah = skippedSlice.any {
                                    it.surahId != mutable[toIdx].surahId || it.ayahNumber != mutable[toIdx].ayahNumber
                                }
                                val errType = if (crossesAyah || skippedCount >= 3) {
                                    TasmeeErrorType.SKIPPED_PASSAGE
                                } else {
                                    TasmeeErrorType.WRONG_SEQUENCE
                                }
                                mutable[skippedIdx] = skippedWord.copy(status = TasmeeWordStatus.MISTAKE)
                                val heardWord = mutable.getOrNull(toIdx)?.displayText.orEmpty()
                                val detail = buildSkippedAyahDetail(skippedSlice, mutable.getOrNull(toIdx))
                                val mistake = buildMistakeInfo(
                                    id = jumpKey,
                                    word = skippedWord,
                                    errorType = errType,
                                    errorDetailAr = detail,
                                    heardWord = heardWord,
                                    confidence = jumpConfidence
                                )
                                return TrackerUpdate(
                                    words = mutable,
                                    currentWordIndex = skippedIdx,
                                    detectedPage = skippedWord.page,
                                    trackingStatus = TrackingStatus.PAUSED_ON_MISTAKE,
                                    statusNoteAr = detail,
                                    mistake = mistake,
                                    shouldFreezeAndStop = true
                                )
                            }
                        }
                    }
                }

                // In Al-Fatiha, the Basmalah IS ayah 1:1. If the very first opening lock lands cleanly
                // on 1:2:1 with no relocated jump, reveal 1:1 as matched instead of asking for it twice
                // or falsely flagging a skipped ayah.
                val isFatihaBasmalahOpeningLock =
                    relocated == null &&
                        maxReachedIndex < 0 &&
                        observedStartIdx != null &&
                        firstLoadedWord?.let { it.surahId == 1 && it.ayahNumber == 1 } == true &&
                        mutable.getOrNull(observedStartIdx)?.let {
                            it.surahId == 1 && it.ayahNumber == 2 && it.wordNumberInAyah == 1
                        } == true
                if (isFatihaBasmalahOpeningLock && observedStartIdx != null) {
                    for (i in 0 until observedStartIdx) {
                        val w = mutable[i]
                        if (w.status != TasmeeWordStatus.MATCHED && w.status != TasmeeWordStatus.REVEALED_BY_HINT) {
                            mutable[i] = w.copy(status = TasmeeWordStatus.MATCHED)
                            newlyMatched++
                        }
                    }
                    maxReachedIndex = observedStartIdx - 1
                }

                // Strict skipped-ayah / skipped-passage guard even when Tilawa does NOT set `relocated`.
                if (relocated == null && observedStartIdx != null && observedStartIdx > maxReachedIndex + 1) {
                    val skippedStart = (maxReachedIndex + 1).coerceIn(0, mutable.lastIndex)
                    val skippedSlice = mutable.subList(skippedStart, observedStartIdx.coerceIn(skippedStart, mutable.size))
                        .filter { it.status != TasmeeWordStatus.MATCHED && it.status != TasmeeWordStatus.REVEALED_BY_HINT }
                    val jumpedWord = mutable.getOrNull(observedStartIdx)
                    val crossesAyah = jumpedWord != null && skippedSlice.any {
                        it.surahId != jumpedWord.surahId || it.ayahNumber != jumpedWord.ayahNumber
                    }
                    val jumpConfidence = topCandidate?.confidence?.toFloat() ?: 0.8f
                    if (skippedSlice.isNotEmpty() &&
                        (crossesAyah || skippedSlice.size >= 2) &&
                        lastSkipAlertAtIndex != skippedStart &&
                        jumpConfidence >= sensitivity.minConfidence * 0.85f
                    ) {
                        val firstSkipped = skippedSlice.first()
                        val firstSkippedListIdx = (skippedStart until observedStartIdx.coerceIn(skippedStart, mutable.size))
                            .firstOrNull {
                                val w = mutable[it]
                                w.status != TasmeeWordStatus.MATCHED && w.status != TasmeeWordStatus.REVEALED_BY_HINT
                            } ?: skippedStart
                        val skipKey = "skip_norel_${firstSkipped.globalWordIndex}_$observedStartIdx"
                        if (reportedMistakeIds.add(skipKey)) {
                            lastSkipAlertAtIndex = skippedStart
                            mutable[firstSkippedListIdx] = firstSkipped.copy(status = TasmeeWordStatus.MISTAKE)
                            val detail = buildSkippedAyahDetail(skippedSlice, jumpedWord)
                            val mistake = buildMistakeInfo(
                                id = skipKey,
                                word = firstSkipped,
                                errorType = TasmeeErrorType.SKIPPED_PASSAGE,
                                errorDetailAr = detail,
                                heardWord = jumpedWord?.displayText.orEmpty(),
                                confidence = jumpConfidence
                            )
                            return TrackerUpdate(
                                words = mutable,
                                currentWordIndex = firstSkippedListIdx,
                                detectedPage = firstSkipped.page,
                                trackingStatus = TrackingStatus.PAUSED_ON_MISTAKE,
                                statusNoteAr = detail,
                                mistake = mistake,
                                shouldFreezeAndStop = true
                            )
                        }
                    }
                }

                // Mark genuinely matched words from observed span (strictly driven by Tilawa's acoustic alignment!)
                if (observedStartIdx != null && observedEndIdx != null && observedStartIdx <= observedEndIdx) {
                    val safeStart = observedStartIdx.coerceIn(0, mutable.lastIndex)
                    val safeEnd = observedEndIdx.coerceIn(safeStart, mutable.lastIndex)
                    for (i in safeStart..safeEnd) {
                        val w = mutable[i]
                        if (w.status != TasmeeWordStatus.MATCHED && w.status != TasmeeWordStatus.REVEALED_BY_HINT && w.status != TasmeeWordStatus.MISTAKE) {
                            mutable[i] = w.copy(status = TasmeeWordStatus.MATCHED)
                            newlyMatched++
                        }
                    }
                    if (safeEnd > maxReachedIndex) {
                        maxReachedIndex = safeEnd
                    }
                    lastConfirmedRef = topCandidate?.spanEnd ?: topCandidate?.word
                }

                // Advance current word pointer cleanly based on Tilawa's expected pointer
                if (expectedIdx != null && expectedIdx in mutable.indices) {
                    // Only fill intermediate words before expectedIdx if we already heard up to expectedIdx - 1
                    // and no open suspected error sits on them.
                    if (expectedIdx > 0 && openSuspectedById.isEmpty()) {
                        val fillStart = (maxOf(0, currentWordIndex - 1)).coerceAtMost(expectedIdx - 1)
                        val fillEnd = expectedIdx - 1
                        if (fillStart <= fillEnd && expectedIdx - fillStart <= 2) {
                            for (i in fillStart..fillEnd) {
                                val w = mutable[i]
                                if (w.status == TasmeeWordStatus.HIDDEN || w.status == TasmeeWordStatus.CURRENT) {
                                    mutable[i] = w.copy(status = TasmeeWordStatus.MATCHED)
                                    newlyMatched++
                                }
                            }
                            if (fillEnd > maxReachedIndex) maxReachedIndex = fillEnd
                        }
                    }
                    nextIndex = expectedIdx
                    lastExpectedIndex = expectedIdx
                    markCurrentPointer(mutable, nextIndex)
                } else if (observedEndIdx != null) {
                    nextIndex = (observedEndIdx + 1).coerceAtMost(mutable.size)
                    lastExpectedIndex = nextIndex
                    if (nextIndex < mutable.size) {
                        markCurrentPointer(mutable, nextIndex)
                    }
                }

                val lastStatus = mutable.lastOrNull()?.status
                val lastConfirmed = lastStatus == TasmeeWordStatus.MATCHED || lastStatus == TasmeeWordStatus.REVEALED_BY_HINT
                val isSurahEndReached = mutable.isNotEmpty() && lastConfirmed && openSuspectedById.isEmpty() && (
                    (event.expected == null && maxReachedIndex >= mutable.lastIndex) ||
                        nextIndex >= mutable.size
                    )
                // In continuous AUTO_BLANK mode, never stop at the end of a Surah; wait for next Surah.
                val isCompleted = isSurahEndReached && !isContinuousAcrossSurahs

                val activeWord = mutable.getOrNull(nextIndex.coerceAtMost(mutable.lastIndex))
                val metaAyah = activeWord?.let { w ->
                    allAyahs.firstOrNull { it.surahId == w.surahId && it.numberInSurah == w.ayahNumber }
                }

                return TrackerUpdate(
                    words = mutable,
                    currentWordIndex = nextIndex,
                    detectedPage = metaAyah?.page ?: activeWord?.page,
                    activeJuz = metaAyah?.juz,
                    activeHizbQuarter = metaAyah?.hizbQuarter,
                    trackingStatus = when {
                        isCompleted -> TrackingStatus.COMPLETED
                        openSuspectedById.isNotEmpty() -> TrackingStatus.VERIFYING_SUSPECTED
                        else -> TrackingStatus.TRACKING_LOCKED
                    },
                    statusNoteAr = when {
                        isCompleted -> "أتممت التسميع بنجاح"
                        isSurahEndReached && isContinuousAcrossSurahs -> "أتممت السورة — ابدأ السورة التالية..."
                        openSuspectedById.isNotEmpty() -> "جارٍ التحقق من كلمة..."
                        else -> "جارٍ المتابعة كلمةً بكلمة..."
                    },
                    newlyMatchedCount = newlyMatched,
                    completed = isCompleted,
                    nextPassagePending = isSurahEndReached && isContinuousAcrossSurahs
                )
            }
            else -> {
                return TrackerUpdate(
                    words = mutable,
                    currentWordIndex = nextIndex,
                    trackingStatus = TrackingStatus.TRACKING_LOCKED,
                    statusNoteAr = "جارٍ الاستماع..."
                )
            }
        }
    }

    private fun handleChecker(
        event: TilawaEvent.Checker,
        currentWords: List<TasmeeWord>,
        currentWordIndex: Int
    ): TrackerUpdate? {
        if (currentWords.isEmpty()) return null
        val mutable = currentWords.toMutableList()
        val locRef = event.location
        val wordIdx = locRef?.let(::indexOf)
            ?: currentWordIndex.coerceIn(0, mutable.lastIndex)
        val targetWord = mutable.getOrNull(wordIdx) ?: return null

        val errorType = TasmeeErrorType.fromTilawaErrorClass(event.errorClass)
        val detailAr = TasmeeErrorType.arabicDetailForClass(event.errorClass)
        val confidence = event.confidence.toFloat().coerceIn(0f, 1f)

        // Pronunciation / Tajweed classes: never freeze session; optionally show subtle non-blocking hint.
        if (!errorType.isMemorizationError) {
            if (!enableTajweedHints) return null
            if (event.state != "confirmed" || confidence < sensitivity.minConfidence) return null
            val hint = TasmeePronunciationHint(
                id = event.id,
                surahId = targetWord.surahId,
                ayahNumber = targetWord.ayahNumber,
                wordNumberInAyah = targetWord.wordNumberInAyah,
                wordDisplayText = targetWord.displayText,
                detailAr = detailAr,
                confidence = confidence
            )
            return TrackerUpdate(
                words = mutable,
                currentWordIndex = currentWordIndex,
                trackingStatus = TrackingStatus.TRACKING_LOCKED,
                statusNoteAr = "ملاحظة تجويد: $detailAr",
                pronunciationHint = hint
            )
        }

        // Memorization errors (`wrong_word`, `omitted_word`, `added_word`, `skipped_passage`)
        when (event.state) {
            "suspected" -> {
                if (confidence < sensitivity.minConfidence * 0.75f) return null
                // Freeze immediately on high-confidence suspected errors so the reciter doesn't keep going past the mistake.
                if (confidence >= sensitivity.immediateSuspectConfidence && reportedMistakeIds.add(event.id)) {
                    openSuspectedById.remove(event.id)
                    mutable[wordIdx] = targetWord.copy(status = TasmeeWordStatus.MISTAKE)
                    val heardDisplay = formatObservedLabel(event.observed, errorType)
                    val mistake = buildMistakeInfo(
                        id = event.id,
                        word = targetWord,
                        errorType = errorType,
                        errorDetailAr = detailAr,
                        heardWord = heardDisplay,
                        confidence = confidence
                    )
                    return TrackerUpdate(
                        words = mutable,
                        currentWordIndex = wordIdx,
                        detectedPage = targetWord.page,
                        trackingStatus = TrackingStatus.PAUSED_ON_MISTAKE,
                        statusNoteAr = "${errorType.labelAr} في «${targetWord.displayText}»",
                        mistake = mistake,
                        shouldFreezeAndStop = true
                    )
                }
                openSuspectedById[event.id] = targetWord
                if (mutable[wordIdx].status != TasmeeWordStatus.MATCHED && mutable[wordIdx].status != TasmeeWordStatus.MISTAKE) {
                    mutable[wordIdx] = targetWord.copy(status = TasmeeWordStatus.SUSPECTED)
                }
                return TrackerUpdate(
                    words = mutable,
                    currentWordIndex = wordIdx,
                    detectedPage = targetWord.page,
                    trackingStatus = TrackingStatus.VERIFYING_SUSPECTED,
                    statusNoteAr = "جارٍ التحقق: ${errorType.labelAr}..."
                )
            }
            "resolved", "uncertain" -> {
                openSuspectedById.remove(event.id)
                if (mutable[wordIdx].status == TasmeeWordStatus.SUSPECTED) {
                    mutable[wordIdx] = targetWord.copy(
                        status = if (event.state == "resolved") TasmeeWordStatus.MATCHED else TasmeeWordStatus.CURRENT
                    )
                }
                return TrackerUpdate(
                    words = mutable,
                    currentWordIndex = currentWordIndex,
                    trackingStatus = TrackingStatus.TRACKING_LOCKED,
                    statusNoteAr = "متابعة التلاوة..."
                )
            }
            "confirmed" -> {
                openSuspectedById.remove(event.id)
                if (confidence < sensitivity.minConfidence) {
                    // Below configured confidence threshold: do not falsely interrupt the reciter.
                    if (mutable[wordIdx].status == TasmeeWordStatus.SUSPECTED) {
                        mutable[wordIdx] = targetWord.copy(status = TasmeeWordStatus.CURRENT)
                    }
                    return TrackerUpdate(
                        words = mutable,
                        currentWordIndex = currentWordIndex,
                        trackingStatus = TrackingStatus.TRACKING_LOCKED,
                        statusNoteAr = "تم تجاوز تنبيه ضعيف الثقة"
                    )
                }
                if (!reportedMistakeIds.add(event.id)) return null

                mutable[wordIdx] = targetWord.copy(status = TasmeeWordStatus.MISTAKE)
                val heardDisplay = formatObservedLabel(event.observed, errorType)
                val mistake = buildMistakeInfo(
                    id = event.id,
                    word = targetWord,
                    errorType = errorType,
                    errorDetailAr = detailAr,
                    heardWord = heardDisplay,
                    confidence = confidence
                )
                return TrackerUpdate(
                    words = mutable,
                    currentWordIndex = wordIdx,
                    detectedPage = targetWord.page,
                    trackingStatus = TrackingStatus.PAUSED_ON_MISTAKE,
                    statusNoteAr = "${errorType.labelAr} في «${targetWord.displayText}»",
                    mistake = mistake,
                    shouldFreezeAndStop = true
                )
            }
            else -> return null
        }
    }

    private fun markCurrentPointer(mutable: MutableList<TasmeeWord>, currentIdx: Int) {
        for (i in mutable.indices) {
            if (i != currentIdx && mutable[i].status == TasmeeWordStatus.CURRENT) {
                mutable[i] = mutable[i].copy(status = TasmeeWordStatus.HIDDEN)
            }
        }
        if (currentIdx in mutable.indices &&
            mutable[currentIdx].status != TasmeeWordStatus.MATCHED &&
            mutable[currentIdx].status != TasmeeWordStatus.MISTAKE &&
            mutable[currentIdx].status != TasmeeWordStatus.REVEALED_BY_HINT &&
            mutable[currentIdx].status != TasmeeWordStatus.SUSPECTED
        ) {
            mutable[currentIdx] = mutable[currentIdx].copy(status = TasmeeWordStatus.CURRENT)
        }
    }

    private fun buildMistakeInfo(
        id: String,
        word: TasmeeWord,
        errorType: TasmeeErrorType,
        errorDetailAr: String,
        heardWord: String,
        confidence: Float
    ): TasmeeMistakeInfo {
        val mutashabihatCount = if (allAyahs.isNotEmpty()) {
            MutashabihatCatalog.findForAyah(word.surahId, word.ayahNumber, allAyahs).size
        } else {
            0
        }
        return TasmeeMistakeInfo(
            id = id,
            wordIndex = word.globalWordIndex,
            surahId = word.surahId,
            surahName = word.surahName,
            ayahNumber = word.ayahNumber,
            wordNumberInAyah = word.wordNumberInAyah,
            page = word.page,
            errorType = errorType,
            errorDetailAr = errorDetailAr,
            expectedWord = word.displayText,
            heardWord = heardWord,
            confidence = confidence,
            mutashabihatCount = mutashabihatCount
        )
    }

    private fun buildSkippedAyahDetail(
        skippedWords: List<TasmeeWord>,
        jumpedToWord: TasmeeWord?
    ): String {
        val skippedAyahs = skippedWords.map { it.ayahNumber }.distinct().sorted()
        val crossesAyah = jumpedToWord != null &&
            skippedWords.any { it.surahId != jumpedToWord.surahId || it.ayahNumber != jumpedToWord.ayahNumber }
        return when {
            crossesAyah && skippedAyahs.size == 1 -> {
                val a = skippedAyahs.first().toArabicDigits()
                if (jumpedToWord != null && jumpedToWord.surahId == skippedWords.first().surahId) {
                    "فوّتّ الآية $a (انتقلت إلى آية ${jumpedToWord.ayahNumber.toArabicDigits()})"
                } else {
                    "فوّتّ الآية $a — ارجع وأكملها بالترتيب"
                }
            }
            crossesAyah && skippedAyahs.size >= 2 -> {
                "فوّتّ ${skippedAyahs.size.toArabicDigits()} آيات (من آية ${skippedAyahs.first().toArabicDigits()} إلى آية ${skippedAyahs.last().toArabicDigits()})"
            }
            skippedWords.size >= 3 -> {
                "تم تجاوز ${skippedWords.size.toArabicDigits()} كلمات دون تلاوتها"
            }
            else -> {
                "الانتقال لكلمة لاحقة قبل إتمام الترتيب الصحيح"
            }
        }
    }

    private fun formatObservedLabel(observedPhonemes: String?, errorType: TasmeeErrorType): String {
        val cleaned = observedPhonemes?.trim().orEmpty()
        val looksArabic = cleaned.any { it in '\u0621'..'\u064A' }
        return when {
            errorType == TasmeeErrorType.OMITTED_WORD -> "لم تُقرأ هذه الكلمة"
            errorType == TasmeeErrorType.SKIPPED_PASSAGE -> "تم تجاوز آيات أو كلمات"
            errorType == TasmeeErrorType.ADDED_WORD -> {
                if (looksArabic) cleaned else "كلمة إضافية ليست في الآية"
            }
            errorType == TasmeeErrorType.WRONG_WORD -> {
                if (looksArabic) cleaned else "كلمة مختلفة عن الموضع المتوقع"
            }
            errorType == TasmeeErrorType.LETTER_MISTAKE -> {
                if (looksArabic) cleaned else "نطق مختلف في حرف أو حركة داخل الكلمة"
            }
            looksArabic -> cleaned
            else -> errorType.labelAr
        }
    }
}
