package com.example.ui.screens

import android.graphics.Typeface
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.local.QcfMushafPageData
import com.example.data.local.QcfWord
import com.example.data.model.QuranFontWeight
import com.example.data.model.formatHizbAndRub
import com.example.data.model.formatJuzOrdinalAr
import com.example.data.model.formatSurahHeaderCornerName
import com.example.data.model.toArabicDigits
import com.example.tasmee.TasmeeMode
import com.example.tasmee.TasmeeSessionState
import com.example.tasmee.TasmeeWord
import com.example.tasmee.TasmeeWordStatus
import com.example.ui.components.QcfGlyphBitmapCache
import com.example.ui.components.SoftwareQcfGlyphImage
import com.example.ui.theme.AmiriFontFamily
import com.example.ui.theme.LocalAlDanafColors
import com.example.ui.theme.UthmanicHafsFontFamily

private sealed interface TasmeeLineSlot {
    val qcfWord: QcfWord
    val mappedWord: TasmeeWord?
    val isVisible: Boolean

    data class RevealedWord(
        override val qcfWord: QcfWord,
        override val mappedWord: TasmeeWord,
        override val isVisible: Boolean = true
    ) : TasmeeLineSlot

    data class ActiveCursorWord(
        override val qcfWord: QcfWord,
        override val mappedWord: TasmeeWord,
        val isSuspected: Boolean,
        override val isVisible: Boolean = false
    ) : TasmeeLineSlot

    data class HiddenWord(
        override val qcfWord: QcfWord,
        override val mappedWord: TasmeeWord? = null,
        override val isVisible: Boolean = false
    ) : TasmeeLineSlot

    data class VerseEndMarker(
        override val qcfWord: QcfWord,
        override val mappedWord: TasmeeWord?,
        override val isVisible: Boolean
    ) : TasmeeLineSlot
}

/**
 * Authentic King Fahd Complex Madinah Mushaf recitation page for Tasmee3.
 * - Distinct real-time states:
 *   - HIDDEN: blank (memorization mode)
 *   - CURRENT: subtle primary underline cursor at exact word position (without spoiling the word)
 *   - SUSPECTED: amber verification underline while Tilawa's local verifier checks audio evidence
 *   - MATCHED: crisp full-ink Arabic glyph revealed immediately upon acoustic match
 *   - REVEALED_BY_HINT: gold-tinted glyph
 *   - MISTAKE: error red highlight + border, clickable for Mutashabihat
 * - Auto-scrolls smoothly to keep the active or mistake word visible on longer passages.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TasmeeMushafPageBody(
    state: TasmeeSessionState,
    qcfPageData: QcfMushafPageData?,
    basmalahQcfFont: FontFamily?,
    basmalahQcfTypeface: Typeface?,
    quranFontWeight: QuranFontWeight,
    surahNameResolver: (Int) -> String,
    onMistakeTap: () -> Unit,
    modifier: Modifier = Modifier
) {
    val extendedColors = LocalAlDanafColors.current
    val frameColor = extendedColors.mushafFrame
    val textColor = MaterialTheme.colorScheme.onBackground
    val primaryColor = MaterialTheme.colorScheme.primary
    val hasMetadata = state.detectedSurahName != null && state.detectedSurahId != null
    val pageNumber = state.detectedPage
    val isSpecialCenteredPage = pageNumber == 1 || pageNumber == 2

    val scrollState = rememberScrollState()
    val lineOffsetsPx = remember(pageNumber) { mutableStateMapOf<Int, Int>() }

    val wordsByAyah = remember(state.words) {
        state.words.groupBy { it.surahId to it.ayahNumber }
    }
    val hasAnyRevealedWord = remember(state.words) {
        state.words.any {
            it.status == TasmeeWordStatus.MATCHED ||
                it.status == TasmeeWordStatus.MISTAKE ||
                it.status == TasmeeWordStatus.REVEALED_BY_HINT
        }
    }

    val activeWord = state.mistake?.let { state.words.getOrNull(it.wordIndex) }
        ?: state.words.getOrNull(state.currentWordIndex.coerceAtMost((state.words.size - 1).coerceAtLeast(0)))

    // Auto-scroll to keep the active/mistake line visible during long passages
    LaunchedEffect(activeWord?.globalWordIndex, qcfPageData?.pageNumber) {
        val targetWord = activeWord ?: return@LaunchedEffect
        val qcf = qcfPageData ?: return@LaunchedEffect
        val lineNum = qcf.lines.entries.firstOrNull { (_, words) ->
            words.any { it.surahId == targetWord.surahId && it.ayahNumber == targetWord.ayahNumber }
        }?.key ?: return@LaunchedEffect
        val targetY = lineOffsetsPx[lineNum] ?: return@LaunchedEffect
        val desired = (targetY - 180).coerceIn(0, scrollState.maxValue)
        scrollState.animateScrollTo(desired)
    }

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .background(extendedColors.mushafPaper)
    ) {
        val isLandscape = maxWidth > maxHeight
        val minPageHeight = (maxHeight - 8.dp).coerceAtLeast(300.dp)
        val horizontalPad = 12.dp
        val density = LocalDensity.current
        val availableLineWidthPx = with(density) {
            (maxWidth - horizontalPad * 2).toPx().coerceAtLeast(100f)
        }
        val textMeasurer = rememberTextMeasurer()

        Box(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(scrollState)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = minPageHeight)
                    .padding(horizontal = horizontalPad, vertical = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    // Authentic Madinah Mushaf top corner header (Juz on right, Surah on left)
                    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 24.dp)
                                .padding(bottom = 4.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = state.activeJuz?.let { formatJuzOrdinalAr(it) } ?: "",
                                fontFamily = AmiriFontFamily,
                                fontSize = if (isLandscape) 18.sp else 14.sp,
                                fontWeight = FontWeight.Bold,
                                color = textColor.copy(alpha = 0.85f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.testTag("tasmee_mushaf_juz_header")
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = state.detectedSurahName?.let { formatSurahHeaderCornerName(it) } ?: "",
                                fontFamily = AmiriFontFamily,
                                fontSize = if (isLandscape) 18.sp else 14.sp,
                                fontWeight = FontWeight.Bold,
                                color = textColor.copy(alpha = 0.85f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.End,
                                modifier = Modifier.testTag("tasmee_mushaf_surah_header")
                            )
                        }
                    }

                    HorizontalDivider(
                        color = frameColor.copy(alpha = 0.22f),
                        thickness = 0.7.dp,
                        modifier = Modifier.padding(bottom = 8.dp)
                    )

                    val activeQcfFont = qcfPageData?.fontFamily
                    val activeQcfTypeface = qcfPageData?.androidTypeface

                    if (hasMetadata && qcfPageData != null && activeQcfFont != null && pageNumber != null) {
                        val maxLine = if (isSpecialCenteredPage) 8 else 15
                        val headersByLine = remember(qcfPageData) {
                            qcfPageData.surahHeaders.groupBy { it.headerLine }
                        }
                        val basmalahLines = remember(qcfPageData) {
                            qcfPageData.surahHeaders.mapNotNull { it.basmalahLine }.toSet()
                        }

                        val lineSlots = remember(qcfPageData, wordsByAyah, maxLine) {
                            val seenCountByAyah = HashMap<Pair<Int, Int>, Int>()
                            val result = HashMap<Int, List<TasmeeLineSlot>>(maxLine)
                            for (lineNum in 1..maxLine) {
                                val rawLine = qcfPageData.lines[lineNum].orEmpty()
                                if (rawLine.isEmpty()) continue
                                val slots = ArrayList<TasmeeLineSlot>(rawLine.size)
                                for (qw in rawLine) {
                                    val key = qw.surahId to qw.ayahNumber
                                    val ayahList = wordsByAyah[key]
                                    if (qw.isVerseEnd) {
                                        val lastWord = ayahList?.lastOrNull()
                                        val revealed = lastWord != null && (
                                            lastWord.status == TasmeeWordStatus.MATCHED ||
                                                lastWord.status == TasmeeWordStatus.MISTAKE ||
                                                lastWord.status == TasmeeWordStatus.REVEALED_BY_HINT
                                            )
                                        slots.add(
                                            TasmeeLineSlot.VerseEndMarker(
                                                qcfWord = qw,
                                                mappedWord = lastWord,
                                                isVisible = revealed
                                            )
                                        )
                                    } else {
                                        val wIdx = seenCountByAyah[key] ?: 0
                                        seenCountByAyah[key] = wIdx + 1
                                        val mapped = ayahList?.getOrNull(wIdx.coerceAtMost((ayahList.size - 1).coerceAtLeast(0)))
                                        when (mapped?.status) {
                                            TasmeeWordStatus.MATCHED,
                                            TasmeeWordStatus.MISTAKE,
                                            TasmeeWordStatus.REVEALED_BY_HINT -> {
                                                slots.add(TasmeeLineSlot.RevealedWord(qw, mapped, isVisible = true))
                                            }
                                            TasmeeWordStatus.CURRENT -> {
                                                slots.add(TasmeeLineSlot.ActiveCursorWord(qw, mapped, isSuspected = false))
                                            }
                                            TasmeeWordStatus.SUSPECTED -> {
                                                slots.add(TasmeeLineSlot.ActiveCursorWord(qw, mapped, isSuspected = true))
                                            }
                                            else -> {
                                                slots.add(TasmeeLineSlot.HiddenWord(qw, mapped, isVisible = false))
                                            }
                                        }
                                    }
                                }
                                result[lineNum] = slots
                            }
                            result
                        }

                        val fittedQcfFontSizeSp = remember(
                            qcfPageData,
                            activeQcfTypeface,
                            availableLineWidthPx,
                            density.fontScale,
                            density.density,
                            isLandscape,
                            isSpecialCenteredPage,
                            quranFontWeight
                        ) {
                            val probeSp = 20f
                            val probePx = probeSp * density.fontScale * density.density
                            val minGapPx = with(density) { (if (isLandscape) 2.dp else 1.dp).toPx() }
                            val targetUsable = availableLineWidthPx * 0.985f
                            var maxRequiredSp = if (isLandscape) 30f else 24f

                            if (activeQcfTypeface != null) {
                                qcfPageData.lines.values.forEach { words ->
                                    if (words.isNotEmpty()) {
                                        val gapSum = (words.size - 1).coerceAtLeast(0) * minGapPx
                                        val measuredTotal = QcfGlyphBitmapCache.measureQcfLineWidthPx(
                                            typeface = activeQcfTypeface,
                                            words = words.map { it.codeV2 },
                                            fontSizePx = probePx,
                                            gapPx = 0f,
                                            fontWeight = quranFontWeight
                                        ).coerceAtLeast(1f)
                                        val usable = (targetUsable - gapSum).coerceAtLeast(40f)
                                        val lineMax = probeSp * (usable / measuredTotal)
                                        if (lineMax < maxRequiredSp) maxRequiredSp = lineMax
                                    }
                                }
                                maxRequiredSp.coerceIn(9f, if (isLandscape) 30f else 24f)
                            } else {
                                val probeStyle = TextStyle(fontFamily = activeQcfFont, fontSize = probeSp.sp)
                                qcfPageData.lines.values.forEach { words ->
                                    if (words.isNotEmpty()) {
                                        val joined = words.joinToString("") { it.codeV2 }
                                        val measured = textMeasurer.measure(
                                            text = joined,
                                            style = probeStyle,
                                            maxLines = 1,
                                            softWrap = false
                                        ).size.width.toFloat().coerceAtLeast(1f)
                                        val gapSum = (words.size - 1).coerceAtLeast(0) * minGapPx
                                        val usable = (targetUsable - gapSum).coerceAtLeast(40f)
                                        val lineMax = probeSp * (usable / measured)
                                        if (lineMax < maxRequiredSp) maxRequiredSp = lineMax
                                    }
                                }
                                maxRequiredSp.coerceIn(9f, if (isLandscape) 30f else 24f)
                            }
                        }

                        if (state.mode == TasmeeMode.RANGE) {
                            Text(
                                text = "من آية ${state.selectedFromAyah.toArabicDigits()} إلى آية ${state.selectedToAyah.toArabicDigits()}",
                                style = MaterialTheme.typography.labelSmall,
                                color = frameColor.copy(alpha = 0.85f),
                                modifier = Modifier.padding(bottom = 4.dp)
                            )
                        }

                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("tasmee_qcf_mushaf_page"),
                            contentAlignment = Alignment.Center
                        ) {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(if (isLandscape) 6.dp else 4.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                for (lineNum in 0..maxLine) {
                                    headersByLine[lineNum]?.forEach { header ->
                                        SurahBannerCartouche(
                                            surahId = header.surahId,
                                            surahName = surahNameResolver(header.surahId),
                                            frameColor = frameColor,
                                            accentColor = primaryColor,
                                            isLandscape = isLandscape
                                        )
                                    }
                                    if (basmalahLines.contains(lineNum)) {
                                        QcfBasmalahRow(
                                            basmalahQcfFont = basmalahQcfFont,
                                            fontSizeSp = fittedQcfFontSizeSp,
                                            textColor = textColor,
                                            isLandscape = isLandscape,
                                            basmalahQcfTypeface = basmalahQcfTypeface,
                                            fontWeight = quranFontWeight
                                        )
                                    }
                                    if (lineNum >= 1) {
                                        val slots = lineSlots[lineNum].orEmpty()
                                        if (slots.isNotEmpty()) {
                                            val useCentered = isSpecialCenteredPage || slots.size <= 4
                                            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                                                Row(
                                                    modifier = Modifier
                                                        .fillMaxWidth()
                                                        .onGloballyPositioned { coords ->
                                                            lineOffsetsPx[lineNum] = coords.positionInParent().y.toInt()
                                                        }
                                                        .testTag("tasmee_qcf_line_$lineNum"),
                                                    horizontalArrangement = if (useCentered) {
                                                        Arrangement.spacedBy(
                                                            if (isLandscape) 10.dp else 5.dp,
                                                            Alignment.CenterHorizontally
                                                        )
                                                    } else {
                                                        Arrangement.SpaceBetween
                                                    },
                                                    verticalAlignment = Alignment.CenterVertically
                                                ) {
                                                    slots.forEach { slot ->
                                                        TasmeeQcfWordSlotView(
                                                            slot = slot,
                                                            pageNumber = pageNumber,
                                                            qcfFont = activeQcfFont,
                                                            qcfTypeface = activeQcfTypeface,
                                                            fontSizeSp = fittedQcfFontSizeSp,
                                                            fontWeight = quranFontWeight,
                                                            frameColor = frameColor,
                                                            primaryColor = primaryColor,
                                                            goldAccent = extendedColors.goldAccent,
                                                            textColor = textColor,
                                                            onMistakeTap = onMistakeTap
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }

                            if (!hasAnyRevealedWord) {
                                TasmeeBlankHintCard(
                                    state = state,
                                    frameColor = frameColor,
                                    textColor = textColor,
                                    compact = true
                                )
                            }
                        }
                    } else {
                        // Fallback when page font isn't cached yet or AUTO_BLANK before lock
                        AnimatedVisibility(visible = hasMetadata, enter = fadeIn()) {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                val sId = state.detectedSurahId ?: 1
                                val sName = state.detectedSurahName ?: ""
                                SurahBannerCartouche(
                                    surahId = sId,
                                    surahName = sName,
                                    frameColor = frameColor,
                                    accentColor = primaryColor,
                                    isLandscape = isLandscape
                                )
                                if (state.showBasmalahBeforeFirstAyah) {
                                    Spacer(modifier = Modifier.height(6.dp))
                                    QcfBasmalahRow(
                                        basmalahQcfFont = basmalahQcfFont,
                                        fontSizeSp = if (isLandscape) 24f else 21f,
                                        textColor = textColor,
                                        isLandscape = isLandscape,
                                        basmalahQcfTypeface = basmalahQcfTypeface,
                                        fontWeight = quranFontWeight
                                    )
                                }
                                if (state.mode == TasmeeMode.RANGE) {
                                    Text(
                                        text = "من آية ${state.selectedFromAyah.toArabicDigits()} إلى آية ${state.selectedToAyah.toArabicDigits()}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = frameColor.copy(alpha = 0.85f),
                                        modifier = Modifier.padding(top = 2.dp, bottom = 6.dp)
                                    )
                                }
                                Spacer(modifier = Modifier.height(8.dp))
                            }
                        }

                        if (!hasAnyRevealedWord) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = if (hasMetadata) 64.dp else 110.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                TasmeeBlankHintCard(
                                    state = state,
                                    frameColor = frameColor,
                                    textColor = textColor,
                                    compact = false
                                )
                            }
                        } else {
                            val visibleWords = remember(state.words) {
                                state.words.filter {
                                    it.status == TasmeeWordStatus.MATCHED ||
                                        it.status == TasmeeWordStatus.MISTAKE ||
                                        it.status == TasmeeWordStatus.REVEALED_BY_HINT ||
                                        it.status == TasmeeWordStatus.SUSPECTED ||
                                        it.status == TasmeeWordStatus.CURRENT
                                }
                            }
                            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                                FlowRow(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 4.dp, vertical = 6.dp)
                                        .testTag("tasmee_mushaf_words_flow"),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    visibleWords.forEach { word ->
                                        TasmeeFallbackWord(
                                            word = word,
                                            onMistakeTap = onMistakeTap
                                        )
                                        if (word.isLastWordOfAyah &&
                                            (word.status == TasmeeWordStatus.MATCHED ||
                                                word.status == TasmeeWordStatus.REVEALED_BY_HINT ||
                                                word.status == TasmeeWordStatus.MISTAKE)
                                        ) {
                                            TasmeeCleanAyahMedallion(
                                                ayahNumber = word.ayahNumber,
                                                borderColor = extendedColors.goldAccent,
                                                textColor = frameColor,
                                                modifier = Modifier.align(Alignment.CenterVertically)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // Bottom authentic Mushaf footer
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 16.dp)
                ) {
                    if (state.activeHizbQuarter != null && state.detectedPage != null) {
                        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                val (hizb, rubLabel) = formatHizbAndRub(state.activeHizbQuarter)
                                Text(
                                    text = "الحزب ${hizb.toArabicDigits()} • $rubLabel",
                                    style = if (isLandscape) MaterialTheme.typography.labelLarge else MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    modifier = Modifier.weight(1f)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                WahyPageNumberOrnament(
                                    pageNumber = state.detectedPage,
                                    isDark = extendedColors.isDark,
                                    isLandscape = isLandscape
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TasmeeQcfWordSlotView(
    slot: TasmeeLineSlot,
    pageNumber: Int,
    qcfFont: FontFamily,
    qcfTypeface: Typeface?,
    fontSizeSp: Float,
    fontWeight: QuranFontWeight,
    frameColor: Color,
    primaryColor: Color,
    goldAccent: Color,
    textColor: Color,
    onMistakeTap: () -> Unit
) {
    val mapped = slot.mappedWord
    val isMistake = slot is TasmeeLineSlot.RevealedWord && mapped?.status == TasmeeWordStatus.MISTAKE
    val isHint = slot is TasmeeLineSlot.RevealedWord && mapped?.status == TasmeeWordStatus.REVEALED_BY_HINT
    val isVerseEnd = slot is TasmeeLineSlot.VerseEndMarker
    val isActiveCursor = slot is TasmeeLineSlot.ActiveCursorWord

    val tintColor = when {
        isMistake -> MaterialTheme.colorScheme.error
        isHint -> primaryColor
        isVerseEnd -> frameColor
        else -> textColor
    }

    val containerModifier = when {
        isMistake -> Modifier
            .minimumInteractiveComponentSize()
            .background(MaterialTheme.colorScheme.errorContainer, RoundedCornerShape(8.dp))
            .border(1.4.dp, MaterialTheme.colorScheme.error, RoundedCornerShape(8.dp))
            .clip(RoundedCornerShape(8.dp))
            .clickable { onMistakeTap() }
            .padding(horizontal = 3.dp, vertical = 1.dp)
            .testTag("tasmee_mistake_word_${mapped.globalWordIndex}")
        isHint -> Modifier
            .background(goldAccent.copy(alpha = 0.22f), RoundedCornerShape(6.dp))
            .padding(horizontal = 2.dp)
        else -> Modifier
    }

    Box(modifier = containerModifier, contentAlignment = Alignment.BottomCenter) {
        Box(modifier = if (slot.isVisible) Modifier else Modifier.alpha(0f)) {
            if (qcfTypeface != null) {
                SoftwareQcfGlyphImage(
                    pageNumber = pageNumber,
                    typeface = qcfTypeface,
                    text = slot.qcfWord.codeV2,
                    fontSizeSp = fontSizeSp,
                    color = tintColor,
                    fontWeight = fontWeight
                )
            } else {
                Text(
                    text = slot.qcfWord.codeV2,
                    fontFamily = qcfFont,
                    fontSize = fontSizeSp.sp,
                    lineHeight = (fontSizeSp * 1.58f).sp,
                    fontWeight = fontWeight.composeWeight,
                    color = tintColor
                )
            }
        }

        // Subtle live tracking cursor / verification indicator WITHOUT spoiling hidden words!
        if (isActiveCursor) {
            val cursorColor = if (slot.isSuspected) goldAccent else primaryColor.copy(alpha = 0.65f)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(if (slot.isSuspected) 3.5.dp else 2.5.dp)
                    .clip(CircleShape)
                    .background(cursorColor)
                    .testTag(if (slot.isSuspected) "tasmee_suspected_cursor" else "tasmee_current_cursor")
            )
        }
    }
}

@Composable
private fun TasmeeFallbackWord(
    word: TasmeeWord,
    onMistakeTap: () -> Unit
) {
    val extendedColors = LocalAlDanafColors.current
    when (word.status) {
        TasmeeWordStatus.MATCHED -> {
            Text(
                text = word.displayText,
                fontFamily = UthmanicHafsFontFamily,
                fontSize = 25.sp,
                lineHeight = 42.sp,
                color = MaterialTheme.colorScheme.onBackground
            )
        }
        TasmeeWordStatus.REVEALED_BY_HINT -> {
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = extendedColors.goldAccent.copy(alpha = 0.22f)
            ) {
                Text(
                    text = word.displayText,
                    fontFamily = UthmanicHafsFontFamily,
                    fontSize = 25.sp,
                    lineHeight = 42.sp,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                )
            }
        }
        TasmeeWordStatus.CURRENT,
        TasmeeWordStatus.SUSPECTED -> {
            val color = if (word.status == TasmeeWordStatus.SUSPECTED) {
                extendedColors.goldAccent
            } else {
                MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)
            }
            Box(
                modifier = Modifier
                    .width(42.dp)
                    .height(34.dp),
                contentAlignment = Alignment.BottomCenter
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(if (word.status == TasmeeWordStatus.SUSPECTED) 4.dp else 2.5.dp)
                        .clip(CircleShape)
                        .background(color)
                )
            }
        }
        TasmeeWordStatus.MISTAKE -> {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.errorContainer,
                border = BorderStroke(1.4.dp, MaterialTheme.colorScheme.error),
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .clip(RoundedCornerShape(10.dp))
                    .clickable { onMistakeTap() }
                    .testTag("tasmee_mistake_word_${word.globalWordIndex}")
            ) {
                Text(
                    text = word.displayText,
                    fontFamily = UthmanicHafsFontFamily,
                    fontSize = 25.sp,
                    lineHeight = 42.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                )
            }
        }
        else -> Unit
    }
}

@Composable
internal fun TasmeeCleanAyahMedallion(
    ayahNumber: Int,
    borderColor: Color,
    textColor: Color,
    modifier: Modifier = Modifier
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .size(28.dp)
            .background(borderColor.copy(alpha = 0.1f), CircleShape)
            .border(1.1.dp, borderColor.copy(alpha = 0.78f), CircleShape)
    ) {
        Text(
            text = ayahNumber.toArabicDigits(),
            fontFamily = AmiriFontFamily,
            fontSize = if (ayahNumber >= 100) 11.sp else 13.sp,
            fontWeight = FontWeight.Bold,
            color = textColor,
            maxLines = 1
        )
    }
}

@Composable
private fun TasmeeBlankHintCard(
    state: TasmeeSessionState,
    frameColor: Color,
    textColor: Color,
    compact: Boolean
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = if (compact) 20.dp else 12.dp)
    ) {
        if (state.listening.isListening) {
            Icon(
                imageVector = Icons.Default.GraphicEq,
                contentDescription = null,
                tint = frameColor.copy(alpha = 0.55f),
                modifier = Modifier.size(34.dp)
            )
        }
        Text(
            text = state.listening.statusNoteAr.ifBlank {
                if (state.mode == TasmeeMode.AUTO_BLANK) {
                    "صفحة مصحف فارغة — اضغط الميكروفون وابدأ من أي موضع"
                } else {
                    "صفحة جاهزة للتسميع — اضغط الميكروفون وابدأ القراءة"
                }
            },
            fontFamily = AmiriFontFamily,
            fontSize = 16.sp,
            color = textColor.copy(alpha = 0.52f),
            textAlign = TextAlign.Center
        )
    }
}
