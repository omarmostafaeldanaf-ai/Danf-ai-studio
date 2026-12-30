package com.example.tasmee

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.local.QuranRepository
import com.example.data.model.Ayah
import com.example.data.model.Surah
import dev.tilawa.Passage
import dev.tilawa.SessionPolicy
import dev.tilawa.TilawaEvent
import dev.tilawa.TilawaSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Coordinates the live offline Tilawa v6 Quran recitation assistant:
 * - Initializes and caches `tilawa-v6-lite-int8` (~41.7 MB total) via [TilawaEngineManager].
 * - Opens real `TilawaSession`s (`startMemorization` for selected range, `startFreeRecitation` for auto-blank).
 * - Streams continuous 16 kHz mono `FloatArray` frames asynchronously via a bounded queue.
 * - Updates word-by-word highlighting strictly from real `TilawaEvent.Position` & `TilawaEvent.Checker` events.
 * - Freezes and alerts immediately on high-confidence memorization mistakes, allowing instant retry or hint reveal.
 */
class TasmeeViewModel(application: Application) : AndroidViewModel(application) {

    private val quranRepository = QuranRepository(application)
    private val audioRecorder = TasmeeAudioRecorder(application)
    private val engineManager = TilawaEngineManager(application)
    private val alertPlayer = TasmeeAlertPlayer(application)

    private val sessionMutex = Mutex()
    private val sessionGeneration = AtomicLong(0L)
    private val collectorGeneration = AtomicLong(0L)

    private val activeSessionRef = AtomicReference<TilawaSession?>(null)
    private var activeSessionModeIsFree: Boolean = false
    private var eventCollectorJob: Job? = null
    private var audioConsumerJob: Job? = null
    private var audioChannel: Channel<Pair<FloatArray, Int>>? = null
    private var activeTracker: TilawaEventTracker? = null

    private val _surahs = MutableStateFlow<List<Surah>>(emptyList())
    val surahs: StateFlow<List<Surah>> = _surahs.asStateFlow()

    private val _state = MutableStateFlow(TasmeeSessionState())
    val state: StateFlow<TasmeeSessionState> = _state.asStateFlow()

    val tilawaInitState: StateFlow<TilawaInitState> = engineManager.initState

    private var cachedAllAyahs: List<Ayah> = emptyList()

    init {
        viewModelScope.launch {
            quranRepository.ensureLoaded()
            val allSurahs = quranRepository.getAllSurahs()
            cachedAllAyahs = quranRepository.getAllAyahs()
            _surahs.value = allSurahs
            // Default to Al-Fatiha (1:1..7) so the user can test immediately.
            val fatihaMax = allSurahs.firstOrNull { it.id == 1 }?.ayahs?.size ?: 7
            _state.update { it.copy(selectedSurahId = 1, selectedFromAyah = 1, selectedToAyah = fatihaMax) }
        }
    }

    fun setMode(mode: TasmeeMode) {
        stopListening()
        _state.update { current ->
            current.copy(
                mode = mode,
                listening = current.listening.copy(
                    errorMessage = null,
                    statusNoteAr = "",
                    isMicSignalFlat = false
                )
            )
        }
    }

    fun setSensitivity(sensitivity: TasmeeSensitivity) {
        _state.update { it.copy(sensitivity = sensitivity) }
    }

    fun setEnableTajweedHints(enabled: Boolean) {
        _state.update { it.copy(enableTajweedHints = enabled) }
    }

    fun setEnableErrorSound(enabled: Boolean) {
        _state.update { it.copy(enableErrorSound = enabled) }
    }

    fun continueToNextSurah() {
        val currentSurahId = _state.value.detectedSurahId ?: _state.value.selectedSurahId
        val nextSurah = _surahs.value.firstOrNull { it.id == currentSurahId + 1 } ?: return
        selectRange(nextSurah.id, 1, nextSurah.ayahs.size.coerceAtLeast(1))
        beginRecitationSession()
        startOrResumeListening()
    }

    fun selectRange(surahId: Int, fromAyah: Int, toAyah: Int) {
        val surah = _surahs.value.firstOrNull { it.id == surahId } ?: return
        val maxAyah = surah.ayahs.size.coerceAtLeast(1)
        val safeFrom = fromAyah.coerceIn(1, maxAyah)
        val safeTo = toAyah.coerceIn(safeFrom, maxAyah)
        _state.update {
            it.copy(
                mode = TasmeeMode.RANGE,
                selectedSurahId = surahId,
                selectedFromAyah = safeFrom,
                selectedToAyah = safeTo,
                listening = it.listening.copy(errorMessage = null)
            )
        }
    }

    fun prepareEngine() {
        viewModelScope.launch {
            engineManager.ensureInitialized()
        }
    }

    fun clearModelCache() {
        stopListening()
        viewModelScope.launch {
            engineManager.clearModelCache()
        }
    }

    fun beginRecitationSession() {
        stopListening()
        val current = _state.value

        if (current.mode == TasmeeMode.RANGE) {
            val surah = _surahs.value.firstOrNull { it.id == current.selectedSurahId }
            val ayahs = surah?.ayahs?.filter {
                it.numberInSurah in current.selectedFromAyah..current.selectedToAyah
            }.orEmpty()
            val firstAyah = ayahs.firstOrNull()
            val words = TasmeeEngine.tokenizeAyahs(ayahs)
            _state.update {
                it.copy(
                    step = TasmeeStep.RECITING,
                    words = words,
                    currentWordIndex = 0,
                    detectedSurahId = firstAyah?.surahId,
                    detectedSurahName = firstAyah?.surahName,
                    detectedStartAyah = firstAyah?.numberInSurah,
                    detectedPage = firstAyah?.page,
                    activeJuz = firstAyah?.juz,
                    activeHizbQuarter = firstAyah?.hizbQuarter,
                    showBasmalahBeforeFirstAyah = (firstAyah != null && firstAyah.showBasmalahBefore && firstAyah.surahId != 1 && firstAyah.surahId != 9),
                    mistake = null,
                    mistakeHistory = emptyList(),
                    latestPronunciationHint = null,
                    isPausedOnMistake = false,
                    isSessionCompleted = false,
                    totalMistakes = 0,
                    totalMatchedWords = 0,
                    activeMutashabihat = emptyList(),
                    listening = TasmeeListeningStatus(
                        trackingStatus = TrackingStatus.IDLE,
                        statusNoteAr = "اضغط الميكروفون وابدأ التلاوة"
                    )
                )
            }
        } else {
            _state.update {
                it.copy(
                    step = TasmeeStep.RECITING,
                    words = emptyList(),
                    currentWordIndex = 0,
                    detectedSurahId = null,
                    detectedSurahName = null,
                    detectedStartAyah = null,
                    detectedPage = null,
                    activeJuz = null,
                    activeHizbQuarter = null,
                    showBasmalahBeforeFirstAyah = false,
                    mistake = null,
                    mistakeHistory = emptyList(),
                    latestPronunciationHint = null,
                    isPausedOnMistake = false,
                    isSessionCompleted = false,
                    totalMistakes = 0,
                    totalMatchedWords = 0,
                    activeMutashabihat = emptyList(),
                    listening = TasmeeListeningStatus(
                        trackingStatus = TrackingStatus.IDLE,
                        statusNoteAr = "صفحة مصحف فارغة — اضغط الميكروفون وابدأ من أي موضع"
                    )
                )
            }
        }
    }

    fun backToSetup() {
        stopListening()
        _state.update {
            it.copy(
                step = TasmeeStep.SETUP,
                activeMutashabihat = emptyList(),
                latestPronunciationHint = null,
                listening = it.listening.copy(
                    errorMessage = null,
                    isMicSignalFlat = false,
                    trackingStatus = TrackingStatus.IDLE
                )
            )
        }
    }

    fun startOrResumeListening(retryFromAyah: Int? = null) {
        val current = _state.value
        if (current.listening.isListening) {
            stopListening()
            return
        }

        if (current.isPausedOnMistake && retryFromAyah == null) {
            clearMistakeHighlightOnly()
        }

        val activeGen = sessionGeneration.incrementAndGet()
        _state.update {
            it.copy(
                isPausedOnMistake = false,
                isSessionCompleted = false,
                latestPronunciationHint = null,
                listening = it.listening.copy(
                    isListening = true,
                    isProcessingAudio = true,
                    trackingStatus = TrackingStatus.INITIALIZING_ENGINE,
                    statusNoteAr = "جارٍ تجهيز التسميع...",
                    errorMessage = null,
                    isMicSignalFlat = false,
                    isSpeechDetected = false,
                    recordingElapsedSec = 0
                )
            )
        }

        viewModelScope.launch {
            val initResult = engineManager.ensureInitialized()
            if (activeGen != sessionGeneration.get()) return@launch

            val engine = initResult.getOrNull()
            if (engine == null) {
                val failMsg = (engineManager.initState.value as? TilawaInitState.Failed)?.messageAr
                    ?: "تعذّر تجهيز التسميع حالياً."
                _state.update {
                    it.copy(
                        listening = it.listening.copy(
                            isListening = false,
                            isProcessingAudio = false,
                            trackingStatus = TrackingStatus.IDLE,
                            statusNoteAr = "",
                            errorMessage = failMsg
                        )
                    )
                }
                return@launch
            }

            val latest = _state.value
            val policy = buildSessionPolicy(latest.sensitivity, latest.enableTajweedHints)
            val tracker = TilawaEventTracker(
                allAyahs = cachedAllAyahs,
                sensitivity = latest.sensitivity,
                enableTajweedHints = latest.enableTajweedHints
            )
            if (latest.words.isNotEmpty()) {
                tracker.reset(latest.words, latest.currentWordIndex)
            }
            activeTracker = tracker

            val sessionResult = runCatching {
                sessionMutex.withLock {
                    disposeActiveSessionLocked()
                    val isFree = latest.mode != TasmeeMode.RANGE || latest.detectedSurahId == null
                    val s = if (!isFree && latest.detectedSurahId != null) {
                        val surahSize = _surahs.value.firstOrNull { it.id == latest.detectedSurahId }?.ayahs?.size
                            ?.coerceAtLeast(latest.selectedToAyah) ?: latest.selectedToAyah
                        val fromAyah = (retryFromAyah ?: latest.selectedFromAyah).coerceIn(1, surahSize)
                        val passage = Passage(
                            surah = latest.detectedSurahId,
                            fromAyah = fromAyah,
                            toAyah = surahSize
                        )
                        engine.startMemorization(passage, policy)
                    } else {
                        // AUTO_BLANK uses free recitation across all 114 surahs.
                        engine.startFreeRecitation(policy)
                    }
                    activeSessionModeIsFree = isFree
                    activeSessionRef.set(s)
                    s
                }
            }

            if (activeGen != sessionGeneration.get()) {
                sessionResult.getOrNull()?.let { runCatching { it.dispose() } }
                return@launch
            }

            val session = sessionResult.getOrNull()
            if (session == null) {
                val err = sessionResult.exceptionOrNull()?.localizedMessage ?: "تعذّر بدء جلسة التسميع."
                _state.update {
                    it.copy(
                        listening = it.listening.copy(
                            isListening = false,
                            isProcessingAudio = false,
                            trackingStatus = TrackingStatus.IDLE,
                            errorMessage = err
                        )
                    )
                }
                return@launch
            }

            // Collect real-time Tilawa events asynchronously off the main thread.
            val startCollectorGen = collectorGeneration.incrementAndGet()
            startEventCollector(session, activeGen, startCollectorGen)

            // Tight bounded FIFO queue prevents multi-second audio lag behind live speech.
            val frameChannel = Channel<Pair<FloatArray, Int>>(
                capacity = 16,
                onBufferOverflow = BufferOverflow.DROP_OLDEST
            )
            audioChannel = frameChannel
            audioConsumerJob?.cancel()
            audioConsumerJob = viewModelScope.launch(Dispatchers.IO) {
                for ((samples, sampleRate) in frameChannel) {
                    if (activeGen != sessionGeneration.get()) break
                    val liveSession = activeSessionRef.get() ?: continue
                    if (liveSession.isEnded) continue
                    try {
                        liveSession.pushAudio(samples, sampleRate)
                    } catch (_: Throwable) {
                        // Ignore errors after session disposal/end or during seamless surah swap
                    }
                }
            }

            _state.update {
                it.copy(
                    listening = it.listening.copy(
                        isProcessingAudio = false,
                        trackingStatus = TrackingStatus.LISTENING_ACQUIRING,
                        statusNoteAr = if (latest.mode == TasmeeMode.AUTO_BLANK && latest.words.isEmpty()) {
                            "ابدأ التلاوة وسأتعرف على السورة والآية تلقائياً..."
                        } else {
                            "جارٍ الاستماع — ابدأ القراءة الآن..."
                        }
                    )
                )
            }

            audioRecorder.startStream(
                scope = viewModelScope,
                onLevelChanged = { level ->
                    if (activeGen == sessionGeneration.get()) {
                        _state.update {
                            if (it.listening.isListening) {
                                it.copy(listening = it.listening.copy(audioLevel = level))
                            } else it
                        }
                    }
                },
                onSpeechDetectedChanged = { speaking ->
                    if (activeGen == sessionGeneration.get()) {
                        _state.update {
                            if (it.listening.isListening) {
                                it.copy(listening = it.listening.copy(isSpeechDetected = speaking))
                            } else it
                        }
                    }
                },
                onElapsedChanged = { sec ->
                    if (activeGen == sessionGeneration.get()) {
                        _state.update {
                            if (it.listening.isListening) {
                                it.copy(listening = it.listening.copy(recordingElapsedSec = sec))
                            } else it
                        }
                    }
                },
                onSignalFlat = { flat ->
                    if (activeGen == sessionGeneration.get()) {
                        _state.update {
                            if (it.listening.isListening) {
                                it.copy(listening = it.listening.copy(isMicSignalFlat = flat))
                            } else it
                        }
                    }
                },
                onAudioFrame = { samples, sampleRate ->
                    if (activeGen == sessionGeneration.get()) {
                        frameChannel.trySend(samples to sampleRate)
                    }
                },
                onInterrupted = { reason ->
                    if (activeGen == sessionGeneration.get()) {
                        stopListening()
                        _state.update {
                            it.copy(
                                listening = it.listening.copy(
                                    errorMessage = reason,
                                    statusNoteAr = "توقف مؤقت"
                                )
                            )
                        }
                    }
                },
                onError = { msg ->
                    if (activeGen == sessionGeneration.get()) {
                        stopListening()
                        _state.update {
                            it.copy(
                                listening = it.listening.copy(
                                    errorMessage = msg,
                                    statusNoteAr = ""
                                )
                            )
                        }
                    }
                }
            )
        }
    }

    private fun startEventCollector(
        session: TilawaSession,
        activeGen: Long,
        collectorGen: Long
    ) {
        eventCollectorJob?.cancel()
        eventCollectorJob = viewModelScope.launch(Dispatchers.Default) {
            try {
                session.events.collect { event ->
                    if (activeGen != sessionGeneration.get() || collectorGen != collectorGeneration.get()) {
                        return@collect
                    }
                    handleTilawaEvent(event, activeGen)
                }
            } catch (_: Throwable) {
                // Session ended or cancelled cleanly
            }
        }
    }

    private fun handleTilawaEvent(event: TilawaEvent, activeGen: Long) {
        if (activeGen != sessionGeneration.get()) return
        val current = _state.value
        if (current.isPausedOnMistake || current.isSessionCompleted) return
        val tracker = activeTracker ?: return

        val isAutoBlank = current.mode == TasmeeMode.AUTO_BLANK
        val isAutoUnseeded = isAutoBlank && current.words.isEmpty()
        val lastWordSurahId = current.words.lastOrNull()?.surahId ?: current.detectedSurahId ?: current.selectedSurahId
        val hasMoreInMushaf = lastWordSurahId < 114 || (
            current.words.lastOrNull()?.let { last ->
                val maxAyah = _surahs.value.firstOrNull { it.id == last.surahId }?.ayahs?.size ?: last.ayahNumber
                last.ayahNumber < maxAyah
            } == true
            )
        val isContinuous = isAutoBlank || hasMoreInMushaf

        val update = tracker.processEvent(
            event = event,
            currentWords = current.words,
            currentWordIndex = current.currentWordIndex,
            isAutoBlankUnseeded = isAutoUnseeded,
            isContinuousAcrossSurahs = isContinuous
        ) ?: return

        // AUTO_BLANK lock or seamless jump to the next Surah / ayah window without stopping the mic.
        val jumpTarget = update.autoLockMatch?.let { Triple(it.surahId, it.ayahNumber, true) }
            ?: update.surahJumpRef?.let { Triple(it.surah, it.ayah, false) }
        if (jumpTarget != null) {
            val (targetSurahId, rawTargetAyahNumber, isInitialLock) = jumpTarget
            val surah = _surahs.value.firstOrNull { it.id == targetSurahId } ?: return

            // In Al-Fatiha, the Basmalah IS ayah 1:1. When free recitation eats the Basmalah
            // as an opening phrase and locks onto 1:2, seed from 1:1 and mark 1:1 as matched
            // so the user never has to recite the Basmalah twice.
            val includeFatihaBasmalahAsMatched = isInitialLock && targetSurahId == 1 && rawTargetAyahNumber == 2
            val seedFromAyah = if (includeFatihaBasmalahAsMatched) 1 else rawTargetAyahNumber

            val passageAyahs = surah.ayahs
                .filter { it.numberInSurah >= seedFromAyah }
                .take(45)
            val firstAyah = passageAyahs.firstOrNull() ?: return
            var seededWords = TasmeeEngine.tokenizeAyahs(passageAyahs)
            var startIdx = 0
            var fatihaPreMatched = 0
            if (includeFatihaBasmalahAsMatched) {
                val ayah2Start = seededWords.indexOfFirst { it.surahId == 1 && it.ayahNumber == 2 }
                if (ayah2Start > 0) {
                    seededWords = seededWords.mapIndexed { idx, w ->
                        when {
                            idx < ayah2Start -> {
                                fatihaPreMatched++
                                w.copy(status = TasmeeWordStatus.MATCHED)
                            }
                            idx == ayah2Start -> w.copy(status = TasmeeWordStatus.CURRENT)
                            else -> w.copy(status = TasmeeWordStatus.HIDDEN)
                        }
                    }
                    startIdx = ayah2Start
                }
            }
            tracker.reset(seededWords, startIdx)

            val postLockUpdate = tracker.processEvent(
                event = event,
                currentWords = seededWords,
                currentWordIndex = startIdx,
                isAutoBlankUnseeded = false,
                isContinuousAcrossSurahs = isContinuous
            )

            val previousMatched = if (isInitialLock) fatihaPreMatched else current.totalMatchedWords
            _state.update {
                it.copy(
                    detectedSurahId = firstAyah.surahId,
                    detectedSurahName = firstAyah.surahName,
                    detectedStartAyah = firstAyah.numberInSurah,
                    detectedPage = firstAyah.page,
                    activeJuz = firstAyah.juz,
                    activeHizbQuarter = firstAyah.hizbQuarter,
                    showBasmalahBeforeFirstAyah = (firstAyah.showBasmalahBefore && firstAyah.surahId != 1 && firstAyah.surahId != 9),
                    words = postLockUpdate?.words ?: seededWords,
                    currentWordIndex = postLockUpdate?.currentWordIndex ?: startIdx,
                    totalMatchedWords = previousMatched + (postLockUpdate?.newlyMatchedCount ?: 0),
                    listening = it.listening.copy(
                        trackingStatus = postLockUpdate?.trackingStatus ?: TrackingStatus.TRACKING_LOCKED,
                        statusNoteAr = if (isInitialLock) {
                            "تم تحديد ${firstAyah.surahName} • آية ${rawTargetAyahNumber}"
                        } else {
                            "انتقال تلقائي إلى ${firstAyah.surahName} • آية ${firstAyah.numberInSurah}"
                        }
                    )
                )
            }
            return
        }

        // Seamless Mushaf-order advancement when the current Surah/window ends.
        if (update.nextPassagePending && !update.shouldFreezeAndStop) {
            val prevTotalMatched = current.totalMatchedWords + update.newlyMatchedCount
            advanceToNextMushafPassage(
                currentWords = update.words,
                prevMatchedTotal = prevTotalMatched,
                activeGen = activeGen
            )
            return
        }

        if (update.shouldFreezeAndStop) {
            stopListening()
            alertPlayer.playMistakeAlert(playSound = current.enableErrorSound, vibrate = true)
        } else if (update.completed) {
            stopListening()
        }

        _state.update { stateNow ->
            val updatedHistory = if (update.mistake != null && stateNow.mistakeHistory.none { it.id == update.mistake.id }) {
                stateNow.mistakeHistory + update.mistake
            } else {
                stateNow.mistakeHistory
            }
            stateNow.copy(
                words = update.words,
                currentWordIndex = update.currentWordIndex,
                detectedPage = update.detectedPage ?: stateNow.detectedPage,
                activeJuz = update.activeJuz ?: stateNow.activeJuz,
                activeHizbQuarter = update.activeHizbQuarter ?: stateNow.activeHizbQuarter,
                mistake = update.mistake ?: stateNow.mistake,
                mistakeHistory = updatedHistory,
                latestPronunciationHint = update.pronunciationHint ?: stateNow.latestPronunciationHint,
                isPausedOnMistake = update.shouldFreezeAndStop,
                isSessionCompleted = update.completed || stateNow.isSessionCompleted,
                totalMatchedWords = stateNow.totalMatchedWords + update.newlyMatchedCount,
                totalMistakes = updatedHistory.size,
                listening = stateNow.listening.copy(
                    trackingStatus = update.trackingStatus,
                    statusNoteAr = update.statusNoteAr,
                    isListening = if (update.shouldFreezeAndStop || update.completed) false else stateNow.listening.isListening,
                    audioLevel = if (update.shouldFreezeAndStop || update.completed) 0f else stateNow.listening.audioLevel,
                    isSpeechDetected = if (update.shouldFreezeAndStop || update.completed) false else stateNow.listening.isSpeechDetected
                )
            )
        }
    }

    private fun advanceToNextMushafPassage(
        currentWords: List<TasmeeWord>,
        prevMatchedTotal: Int,
        activeGen: Long
    ) {
        val lastWord = currentWords.lastOrNull() ?: return
        val currentSurah = _surahs.value.firstOrNull { it.id == lastWord.surahId } ?: return
        val needNewSurah = lastWord.ayahNumber >= currentSurah.ayahs.size

        val nextSurah: Surah?
        val nextFromAyah: Int
        if (!needNewSurah) {
            nextSurah = currentSurah
            nextFromAyah = lastWord.ayahNumber + 1
        } else {
            nextSurah = _surahs.value.firstOrNull { it.id == currentSurah.id + 1 }
            nextFromAyah = 1
        }

        if (nextSurah == null) {
            // Reached the end of Surah An-Nas (114:6) — entire Quran complete!
            stopListening()
            _state.update {
                it.copy(
                    words = currentWords,
                    totalMatchedWords = prevMatchedTotal,
                    isSessionCompleted = true,
                    listening = it.listening.copy(
                        isListening = false,
                        trackingStatus = TrackingStatus.COMPLETED,
                        statusNoteAr = "أتممت التسميع بنجاح"
                    )
                )
            }
            return
        }

        val nextAyahs = nextSurah.ayahs
            .filter { it.numberInSurah >= nextFromAyah }
            .take(45)
        val firstAyah = nextAyahs.firstOrNull() ?: return
        val nextWords = TasmeeEngine.tokenizeAyahs(nextAyahs)

        val tracker = activeTracker
        tracker?.reset(nextWords, 0)

        val prevSurahName = currentSurah.name
        _state.update {
            it.copy(
                selectedSurahId = if (needNewSurah) nextSurah.id else it.selectedSurahId,
                selectedFromAyah = if (needNewSurah) 1 else it.selectedFromAyah,
                selectedToAyah = if (needNewSurah) nextSurah.ayahs.size.coerceAtLeast(1) else it.selectedToAyah,
                detectedSurahId = firstAyah.surahId,
                detectedSurahName = firstAyah.surahName,
                detectedStartAyah = firstAyah.numberInSurah,
                detectedPage = firstAyah.page,
                activeJuz = firstAyah.juz,
                activeHizbQuarter = firstAyah.hizbQuarter,
                showBasmalahBeforeFirstAyah = (firstAyah.showBasmalahBefore && firstAyah.surahId != 1 && firstAyah.surahId != 9),
                words = nextWords,
                currentWordIndex = 0,
                totalMatchedWords = prevMatchedTotal,
                mistake = null,
                isPausedOnMistake = false,
                listening = it.listening.copy(
                    trackingStatus = TrackingStatus.TRACKING_LOCKED,
                    statusNoteAr = if (needNewSurah) {
                        "أتممت $prevSurahName — ابدأ ${firstAyah.surahName}"
                    } else {
                        "أكمل من ${firstAyah.surahName} • آية ${firstAyah.numberInSurah}"
                    }
                )
            )
        }

        // If the running Tilawa session is bounded to a single surah (RANGE mode),
        // seamlessly swap to the next surah session WITHOUT stopping the microphone.
        if (needNewSurah && !activeSessionModeIsFree) {
            val newCollectorGen = collectorGeneration.incrementAndGet()
            eventCollectorJob?.cancel()
            val latest = _state.value
            val policy = buildSessionPolicy(latest.sensitivity, latest.enableTajweedHints)
            viewModelScope.launch {
                val engine = engineManager.currentEngineOrNull() ?: return@launch
                if (activeGen != sessionGeneration.get() || newCollectorGen != collectorGeneration.get()) return@launch
                val swapResult = runCatching {
                    sessionMutex.withLock {
                        if (activeGen != sessionGeneration.get() || newCollectorGen != collectorGeneration.get()) {
                            return@withLock null
                        }
                        disposeActiveSessionLocked()
                        val passage = Passage(
                            surah = nextSurah.id,
                            fromAyah = 1,
                            toAyah = nextSurah.ayahs.size.coerceAtLeast(1)
                        )
                        val newSession = engine.startMemorization(passage, policy)
                        activeSessionRef.set(newSession)
                        newSession
                    }
                }
                val newSession = swapResult.getOrNull() ?: return@launch
                if (activeGen == sessionGeneration.get() && newCollectorGen == collectorGeneration.get()) {
                    startEventCollector(newSession, activeGen, newCollectorGen)
                } else {
                    runCatching { newSession.dispose() }
                }
            }
        }
    }

    fun finishSessionManually() {
        stopListening()
        val current = _state.value
        if (current.words.isEmpty()) return
        _state.update {
            it.copy(
                isSessionCompleted = true,
                isPausedOnMistake = false,
                listening = it.listening.copy(
                    trackingStatus = TrackingStatus.COMPLETED,
                    statusNoteAr = "تم إنهاء الجلسة"
                )
            )
        }
    }

    fun stopListening() {
        sessionGeneration.incrementAndGet()
        collectorGeneration.incrementAndGet()
        audioRecorder.stop()
        audioChannel?.close()
        audioChannel = null
        audioConsumerJob?.cancel()
        audioConsumerJob = null
        eventCollectorJob?.cancel()
        eventCollectorJob = null

        viewModelScope.launch(Dispatchers.IO) {
            sessionMutex.withLock {
                disposeActiveSessionLocked()
            }
        }

        _state.update {
            it.copy(
                listening = it.listening.copy(
                    isListening = false,
                    isProcessingAudio = false,
                    audioLevel = 0f,
                    isSpeechDetected = false,
                    recordingElapsedSec = 0,
                    trackingStatus = when {
                        it.isPausedOnMistake -> TrackingStatus.PAUSED_ON_MISTAKE
                        it.isSessionCompleted -> TrackingStatus.COMPLETED
                        else -> TrackingStatus.IDLE
                    }
                )
            )
        }
    }

    private suspend fun disposeActiveSessionLocked() {
        val s = activeSessionRef.getAndSet(null)
        if (s != null) {
            runCatching { if (!s.isEnded) s.end() }
            runCatching { s.dispose() }
        }
    }

    private fun clearMistakeHighlightOnly() {
        _state.update { current ->
            val idx = current.mistake?.wordIndex ?: return@update current
            val mutable = current.words.toMutableList()
            if (idx in mutable.indices) {
                mutable[idx] = mutable[idx].copy(status = TasmeeWordStatus.CURRENT)
            }
            current.copy(
                words = mutable,
                mistake = null,
                isPausedOnMistake = false
            )
        }
    }

    fun retryFromMistake() {
        val mistakeAyah = _state.value.mistake?.ayahNumber
        clearMistakeHighlightOnly()
        startOrResumeListening(retryFromAyah = mistakeAyah)
    }

    fun revealCurrentMistakeWordAndContinue() {
        val current = _state.value
        val idx = current.mistake?.wordIndex ?: current.currentWordIndex
        val mutable = current.words.toMutableList()
        if (idx in mutable.indices) {
            mutable[idx] = mutable[idx].copy(status = TasmeeWordStatus.REVEALED_BY_HINT)
        }
        val nextIdx = (idx + 1).coerceAtMost(mutable.size)
        val completed = nextIdx >= mutable.size
        if (!completed && nextIdx in mutable.indices) {
            mutable[nextIdx] = mutable[nextIdx].copy(status = TasmeeWordStatus.CURRENT)
        }
        val resumeAyah = if (!completed) mutable.getOrNull(nextIdx)?.ayahNumber else null
        _state.update {
            it.copy(
                words = mutable,
                currentWordIndex = nextIdx,
                mistake = null,
                isPausedOnMistake = false,
                isSessionCompleted = completed,
                activeMutashabihat = emptyList(),
                listening = it.listening.copy(
                    trackingStatus = if (completed) TrackingStatus.COMPLETED else TrackingStatus.IDLE,
                    statusNoteAr = if (completed) "أتممت التسميع بنجاح" else "تم كشف الكلمة — اضغط الميكروفون أو واصل القراءة"
                )
            )
        }
        if (!completed && resumeAyah != null) {
            startOrResumeListening(retryFromAyah = resumeAyah)
        }
    }

    fun dismissPronunciationHint() {
        _state.update { it.copy(latestPronunciationHint = null) }
    }

    fun openMutashabihatForMistake() {
        val m = _state.value.mistake ?: return
        val entries = MutashabihatCatalog.findForAyah(m.surahId, m.ayahNumber, cachedAllAyahs)
        _state.update { it.copy(activeMutashabihat = entries) }
    }

    fun dismissMutashabihat() {
        _state.update { it.copy(activeMutashabihat = emptyList()) }
    }

    fun clearError() {
        _state.update { it.copy(listening = it.listening.copy(errorMessage = null)) }
    }

    fun resetSession() {
        beginRecitationSession()
    }

    private fun buildSessionPolicy(
        sensitivity: TasmeeSensitivity,
        enableTajweedHints: Boolean
    ): SessionPolicy = SessionPolicy(
        confirm = SessionPolicy.Confirm.AfterDelay(ms = sensitivity.confirmDelayMs),
        minConfidence = sensitivity.minConfidence,
        countSelfCorrections = false,
        evidenceMs = sensitivity.evidenceMs,
        pronunciation = if (enableTajweedHints) {
            SessionPolicy.Pronunciation.All
        } else {
            // Always keep consonant/vowel letter-change checks enabled so 1–2 letter errors are caught!
            SessionPolicy.Pronunciation.Only(TasmeeErrorType.LETTER_MISTAKE_CLASSES)
        }
    )

    override fun onCleared() {
        sessionGeneration.incrementAndGet()
        collectorGeneration.incrementAndGet()
        audioRecorder.stop()
        audioChannel?.close()
        audioConsumerJob?.cancel()
        eventCollectorJob?.cancel()
        val s = activeSessionRef.getAndSet(null)
        val manager = engineManager
        kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
            if (s != null) {
                runCatching { s.dispose() }
            }
            runCatching { manager.dispose() }
        }
        super.onCleared()
    }
}
