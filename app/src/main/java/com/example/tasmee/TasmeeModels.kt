package com.example.tasmee

import com.example.data.model.Ayah

enum class TasmeeMode(val id: String, val labelAr: String, val subtitleAr: String) {
    AUTO_BLANK(
        id = "auto_blank",
        labelAr = "تلقائي (صفحة مصحف فاضية)",
        subtitleAr = "ابدأ التلاوة في أي موضع وسيتعرف المحرك على السورة والآية تلقائياً"
    ),
    RANGE(
        id = "range",
        labelAr = "محدد (سورة وآيات)",
        subtitleAr = "اختر السورة ومن آية إلى آية للتسميع المركز"
    )
}

enum class TasmeeSensitivity(
    val id: String,
    val labelAr: String,
    val descriptionAr: String,
    val minConfidence: Double,
    val immediateSuspectConfidence: Float,
    val confirmDelayMs: Long,
    val evidenceMs: Int
) {
    STRICT(
        id = "strict",
        labelAr = "دقيق",
        descriptionAr = "يرصد تبديل الحروف والتشكيل ويوقفك فوراً",
        minConfidence = 0.48,
        immediateSuspectConfidence = 0.68f,
        confirmDelayMs = 0L,
        evidenceMs = 80
    ),
    BALANCED(
        id = "balanced",
        labelAr = "متوازن",
        descriptionAr = "توازن سريع لرصد أخطاء الكلمات والحروف",
        minConfidence = 0.56,
        immediateSuspectConfidence = 0.76f,
        confirmDelayMs = 150L,
        evidenceMs = 120
    ),
    RELAXED(
        id = "relaxed",
        labelAr = "هادئ",
        descriptionAr = "ينتظر دليلاً صوتياً أوضح قبل التوقف",
        minConfidence = 0.68,
        immediateSuspectConfidence = 0.86f,
        confirmDelayMs = 350L,
        evidenceMs = 200
    )
}

enum class TasmeeErrorType(
    val id: String,
    val labelAr: String,
    val isMemorizationError: Boolean
) {
    WRONG_WORD("wrong_word", "كلمة خاطئة", true),
    OMITTED_WORD("omitted_word", "كلمة ساقطة", true),
    ADDED_WORD("added_word", "كلمة زائدة", true),
    SKIPPED_PASSAGE("skipped_passage", "تجاوز مقطع من الآية", true),
    REPEATED_WORD("repeated_word", "تكرار كلمة", true),
    WRONG_SEQUENCE("wrong_sequence", "ترتيب غير صحيح", true),
    LETTER_MISTAKE("letter_mistake", "تبديل حرف / تشكيل", true),
    PRONUNCIATION("pronunciation", "ملاحظة نطق وتجويد", false);

    companion object {
        /**
         * Tilawa v6 letter/vowel substitution classes that must always stay enabled
         * so 1–2 letter mistakes inside a word are actually detected instead of ignored.
         */
        val LETTER_MISTAKE_CLASSES: List<String> = listOf(
            "short_vowel",
            "long_vowel",
            "missing_shadda",
            "consonant_h_ha",
            "consonant_ain_hamza",
            "consonant_sad_sin",
            "consonant_dad_dal",
            "consonant_ta_ta",
            "consonant_qaf_kaf",
            "consonant_dhal_zay",
            "consonant_tha_sin",
            "consonant_zha_dhal",
            "consonant_kha_ha",
            "consonant_shin_sin",
            "consonant_other"
        )

        fun fromTilawaErrorClass(raw: String): TasmeeErrorType = when {
            raw == "wrong_word" -> WRONG_WORD
            raw == "omitted_word" -> OMITTED_WORD
            raw == "added_word" -> ADDED_WORD
            raw == "skipped_passage" -> SKIPPED_PASSAGE
            raw in LETTER_MISTAKE_CLASSES -> LETTER_MISTAKE
            else -> PRONUNCIATION
        }

        fun arabicDetailForClass(raw: String): String = when (raw) {
            "wrong_word" -> "استبدال كلمة بأخرى"
            "omitted_word" -> "نسيان كلمة من الآية"
            "added_word" -> "زيادة كلمة ليست في الآية"
            "skipped_passage" -> "الانتقال لموضع لاحق وتجاوز كلمات"
            "short_vowel" -> "تشكيل / حركة قصيرة"
            "long_vowel" -> "مدّ / حركة طويلة"
            "vowel_length" -> "مقدار المد"
            "consonant_h_ha" -> "التمييز بين الهاء والحاء"
            "consonant_ain_hamza" -> "التمييز بين العين والهمزة"
            "consonant_sad_sin" -> "التمييز بين الصاد والسين"
            "consonant_dad_dal" -> "التمييز بين الضاد والدال"
            "consonant_ta_ta" -> "التمييز بين الطاء والتاء"
            "consonant_qaf_kaf" -> "التمييز بين القاف والكاف"
            "consonant_dhal_zay" -> "التمييز بين الذال والزاي"
            "consonant_tha_sin" -> "التمييز بين الثاء والسين"
            "consonant_zha_dhal" -> "التمييز بين الظاء والذال"
            "consonant_kha_ha" -> "التمييز بين الخاء والحاء"
            "consonant_shin_sin" -> "التمييز بين الشين والسين"
            "consonant_other" -> "مخرج حرف"
            "missing_shadda" -> "تشديد ناقص"
            "madd_natural" -> "مد طبيعي"
            "tafkheem" -> "تفخيم أو ترقيق"
            "ghunna" -> "غُنّة"
            "qalqalah" -> "قلقلة"
            else -> "ملاحظة في التلاوة"
        }
    }
}

enum class TasmeeWordStatus {
    HIDDEN,
    CURRENT,
    SUSPECTED,
    MATCHED,
    MISTAKE,
    REVEALED_BY_HINT
}

data class TasmeeWord(
    val globalWordIndex: Int,
    val surahId: Int,
    val surahName: String,
    val ayahNumber: Int,
    val wordNumberInAyah: Int = 1, // 1-based to match Tilawa ref-v6-45 WordRef(surah, ayah, word)
    val page: Int,
    val displayText: String,
    val normalizedText: String,
    val isLastWordOfAyah: Boolean,
    val status: TasmeeWordStatus = TasmeeWordStatus.HIDDEN
)

data class TasmeeMistakeInfo(
    val id: String = "",
    val wordIndex: Int,
    val surahId: Int,
    val surahName: String,
    val ayahNumber: Int,
    val wordNumberInAyah: Int = 1,
    val page: Int,
    val errorType: TasmeeErrorType = TasmeeErrorType.WRONG_WORD,
    val errorDetailAr: String = "استبدال كلمة بأخرى",
    val expectedWord: String,
    val heardWord: String,
    val confidence: Float = 1f,
    val mutashabihatCount: Int = 0
)

data class TasmeePronunciationHint(
    val id: String,
    val surahId: Int,
    val ayahNumber: Int,
    val wordNumberInAyah: Int,
    val wordDisplayText: String,
    val detailAr: String,
    val confidence: Float
)

data class MutashabihatRef(
    val surahId: Int,
    val ayahNumber: Int
)

data class MutashabihatGroup(
    val id: String,
    val titleAr: String,
    val tipAr: String,
    val refs: List<MutashabihatRef>
)

data class MutashabihatEntry(
    val ayah: Ayah,
    val groupTitleAr: String,
    val tipAr: String,
    val isCurrent: Boolean
)

data class AutoDetectMatch(
    val surahId: Int,
    val surahName: String,
    val startAyahNumber: Int,
    val page: Int,
    val confidence: Float
)

data class TilawaAssetSpec(
    val key: String,
    val nameAr: String,
    val fileName: String,
    val expectedBytes: Long
) {
    val sizeMbFormatted: String
        get() = String.format(java.util.Locale.US, "%.1f", expectedBytes / (1024.0 * 1024.0))
}

val TILAWA_V6_LITE_ASSETS: List<TilawaAssetSpec> = listOf(
    TilawaAssetSpec(
        key = "model",
        nameAr = "النموذج الصوتي المتدفق (tilawa-v6-lite-int8)",
        fileName = "model.onnx",
        expectedBytes = 25_730_001L
    ),
    TilawaAssetSpec(
        key = "verifier",
        nameAr = "مدقّق الأخطاء المحلي (tilawa-v6-verifier-int8)",
        fileName = "verifier.onnx",
        expectedBytes = 13_692_713L
    ),
    TilawaAssetSpec(
        key = "reference",
        nameAr = "مرجع رواية حفص (ref-v6-45)",
        fileName = "ref-v6-45.json",
        expectedBytes = 2_274_422L
    )
)

val TILAWA_V6_LITE_TOTAL_BYTES: Long = TILAWA_V6_LITE_ASSETS.sumOf { it.expectedBytes }
val TILAWA_V6_LITE_TOTAL_MB_TEXT: String =
    String.format(java.util.Locale.US, "%.1f", TILAWA_V6_LITE_TOTAL_BYTES / (1024.0 * 1024.0))

sealed class TilawaInitState {
    data class NotLoaded(
        val isCachedOnDevice: Boolean,
        val cachedBytes: Long
    ) : TilawaInitState()

    data class Loading(
        val stageAr: String,
        val fileKey: String = "",
        val loadedBytes: Long = 0L,
        val totalBytes: Long = TILAWA_V6_LITE_TOTAL_BYTES,
        val progress: Float = 0f
    ) : TilawaInitState()

    data class Ready(
        val modelId: String,
        val modelVersion: String,
        val referenceVersion: String,
        val backend: String,
        val cachedBytes: Long,
        val supportedErrorClasses: List<String>
    ) : TilawaInitState()

    data class Failed(
        val messageAr: String,
        val isLikelyOffline: Boolean
    ) : TilawaInitState()
}

enum class TrackingStatus {
    IDLE,
    INITIALIZING_ENGINE,
    LISTENING_ACQUIRING,
    TRACKING_LOCKED,
    AMBIGUOUS,
    VERIFYING_SUSPECTED,
    PAUSED_ON_MISTAKE,
    LOST,
    COMPLETED
}

data class TasmeeListeningStatus(
    val isListening: Boolean = false,
    val isProcessingAudio: Boolean = false,
    val trackingStatus: TrackingStatus = TrackingStatus.IDLE,
    val audioLevel: Float = 0f,
    val isSpeechDetected: Boolean = false,
    val isMicSignalFlat: Boolean = false,
    val recordingElapsedSec: Int = 0,
    val lastHeardNote: String = "",
    val statusNoteAr: String = "",
    val errorMessage: String? = null
)

enum class TasmeeStep {
    SETUP,
    RECITING
}

data class TasmeeSessionState(
    val step: TasmeeStep = TasmeeStep.SETUP,
    val mode: TasmeeMode = TasmeeMode.RANGE,
    val sensitivity: TasmeeSensitivity = TasmeeSensitivity.BALANCED,
    val enableTajweedHints: Boolean = false,
    val enableErrorSound: Boolean = true,
    val selectedSurahId: Int = 1,
    val selectedFromAyah: Int = 1,
    val selectedToAyah: Int = 7,
    val detectedSurahName: String? = null,
    val detectedSurahId: Int? = null,
    val detectedPage: Int? = null,
    val detectedStartAyah: Int? = null,
    val activeJuz: Int? = null,
    val activeHizbQuarter: Int? = null,
    val showBasmalahBeforeFirstAyah: Boolean = false,
    val words: List<TasmeeWord> = emptyList(),
    val currentWordIndex: Int = 0,
    val mistake: TasmeeMistakeInfo? = null,
    val mistakeHistory: List<TasmeeMistakeInfo> = emptyList(),
    val latestPronunciationHint: TasmeePronunciationHint? = null,
    val isPausedOnMistake: Boolean = false,
    val isSessionCompleted: Boolean = false,
    val totalMistakes: Int = 0,
    val totalMatchedWords: Int = 0,
    val listening: TasmeeListeningStatus = TasmeeListeningStatus(),
    val activeMutashabihat: List<MutashabihatEntry> = emptyList()
)
