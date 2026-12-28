package com.example.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CompareArrows
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.RecordVoiceOver
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.data.local.MushafPageCacheManager
import com.example.data.local.QcfMushafPageData
import com.example.data.model.QuranFontWeight
import com.example.data.model.toArabicDigits
import com.example.tasmee.TasmeeMode
import com.example.tasmee.TasmeeStep
import com.example.tasmee.TasmeeViewModel
import com.example.tasmee.TilawaInitState
import com.example.tasmee.TrackingStatus
import com.example.ui.theme.LocalAlDanafColors
import com.example.ui.theme.UthmanicHafsFontFamily
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TasmeeScreen(
    mushafCacheManager: MushafPageCacheManager,
    quranFontWeight: QuranFontWeight = QuranFontWeight.NORMAL,
    onOpenQuranPage: (Int) -> Unit,
    onBack: () -> Unit,
    tasmeeViewModel: TasmeeViewModel = viewModel()
) {
    val context = LocalContext.current
    val extendedColors = LocalAlDanafColors.current
    val state by tasmeeViewModel.state.collectAsStateWithLifecycle()
    val surahs by tasmeeViewModel.surahs.collectAsStateWithLifecycle()
    val initState by tasmeeViewModel.tilawaInitState.collectAsStateWithLifecycle()

    var showModelSheet by remember { mutableStateOf(false) }
    var showSummarySheet by remember { mutableStateOf(false) }
    var showSurahPicker by remember { mutableStateOf(false) }
    var permissionDeniedBanner by remember { mutableStateOf(false) }

    var activeQcfPageData by remember { mutableStateOf<QcfMushafPageData?>(null) }
    val basmalahQcfFont = remember(mushafCacheManager) { mushafCacheManager.getBasmalahQcfFont() }
    val basmalahQcfTypeface = remember(mushafCacheManager) { mushafCacheManager.getBasmalahQcfTypeface() }

    val targetPage = state.detectedPage
    LaunchedEffect(targetPage, mushafCacheManager) {
        if (targetPage != null) {
            val cached = mushafCacheManager.getCachedPage(targetPage)
            activeQcfPageData = cached ?: mushafCacheManager.getOrLoadPage(targetPage)
            mushafCacheManager.prefetchAround(targetPage)
        } else {
            activeQcfPageData = null
        }
    }

    val selectedSurah = remember(surahs, state.selectedSurahId) {
        surahs.firstOrNull { it.id == state.selectedSurahId }
    }
    val maxAyahInSurah = (selectedSurah?.ayahs?.size ?: 7).coerceAtLeast(1)
    val surahNameResolver: (Int) -> String = remember(surahs) {
        { id -> surahs.firstOrNull { it.id == id }?.name.orEmpty() }
    }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            permissionDeniedBanner = false
            tasmeeViewModel.startOrResumeListening()
        } else {
            permissionDeniedBanner = true
        }
    }

    val triggerMicAction: () -> Unit = {
        if (state.listening.isListening) {
            tasmeeViewModel.stopListening()
        } else {
            val hasMic = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            if (hasMic) {
                permissionDeniedBanner = false
                tasmeeViewModel.startOrResumeListening()
            } else {
                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
    }

    BackHandler {
        if (state.step == TasmeeStep.RECITING) {
            tasmeeViewModel.backToSetup()
        } else {
            tasmeeViewModel.stopListening()
            onBack()
        }
    }

    DisposableEffect(Unit) {
        onDispose { tasmeeViewModel.stopListening() }
    }

    if (state.step == TasmeeStep.SETUP) {
        TasmeeSetupContent(
            state = state,
            initState = initState,
            selectedSurah = selectedSurah,
            maxAyahInSurah = maxAyahInSurah,
            onSelectMode = { tasmeeViewModel.setMode(it) },
            onSelectSensitivity = { tasmeeViewModel.setSensitivity(it) },
            onToggleTajweedHints = { tasmeeViewModel.setEnableTajweedHints(it) },
            onToggleErrorSound = { tasmeeViewModel.setEnableErrorSound(it) },
            onOpenSurahPicker = { showSurahPicker = true },
            onRangeChange = { from, to -> tasmeeViewModel.selectRange(state.selectedSurahId, from, to) },
            onOpenModelInfo = { showModelSheet = true },
            onPrepareEngine = { tasmeeViewModel.prepareEngine() },
            onStartReciting = { tasmeeViewModel.beginRecitationSession() },
            onBack = {
                tasmeeViewModel.stopListening()
                onBack()
            }
        )
    } else {
        val frameColor = extendedColors.mushafFrame
        val textColor = MaterialTheme.colorScheme.onBackground

        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(extendedColors.mushafPaper)
                .statusBarsPadding()
                .testTag("tasmee_mushaf_screen")
        ) {
            // Minimal Mushaf-mode top bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = { tasmeeViewModel.backToSetup() },
                        modifier = Modifier.testTag("tasmee_back_to_setup_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "العودة لإعدادات التسميع",
                            tint = textColor.copy(alpha = 0.85f)
                        )
                    }
                    Surface(
                        shape = CircleShape,
                        color = frameColor.copy(alpha = 0.14f)
                    ) {
                        Text(
                            text = buildString {
                                append(if (state.mode == TasmeeMode.RANGE) "محدد" else "تلقائي")
                                append(" • ")
                                append("Tilawa v6 أوفلاين")
                            },
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                        )
                    }
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (state.totalMatchedWords > 0 || state.totalMistakes > 0) {
                        Text(
                            text = "✓ ${state.totalMatchedWords.toArabicDigits()} • ✗ ${state.totalMistakes.toArabicDigits()}",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = textColor.copy(alpha = 0.72f),
                            modifier = Modifier.padding(end = 2.dp)
                        )
                    }
                    if (state.words.isNotEmpty() && !state.isSessionCompleted) {
                        IconButton(
                            onClick = { tasmeeViewModel.finishSessionManually() },
                            modifier = Modifier.testTag("tasmee_finish_button")
                        ) {
                            Icon(
                                imageVector = Icons.Default.DoneAll,
                                contentDescription = "إنهاء وعرض الملخص",
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }
                    }
                    IconButton(
                        onClick = { tasmeeViewModel.setEnableErrorSound(!state.enableErrorSound) },
                        modifier = Modifier.testTag("tasmee_sound_toggle_button")
                    ) {
                        Icon(
                            imageVector = if (state.enableErrorSound) Icons.Default.VolumeUp else Icons.Default.VolumeOff,
                            contentDescription = if (state.enableErrorSound) "كتم صوت تنبيه الخطأ" else "تفعيل صوت تنبيه الخطأ",
                            tint = if (state.enableErrorSound) MaterialTheme.colorScheme.primary else textColor.copy(alpha = 0.55f)
                        )
                    }
                    IconButton(
                        onClick = { tasmeeViewModel.resetSession() },
                        modifier = Modifier.testTag("tasmee_reset_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = "مسح الصفحة والبدء من جديد",
                            tint = textColor.copy(alpha = 0.8f)
                        )
                    }
                }
            }

            // Inline status strips (download progress, mic permission, flat signal, errors, optional Tajweed hint)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (initState is TilawaInitState.Loading) {
                    val loading = initState as TilawaInitState.Loading
                    val dlMb = String.format(Locale.US, "%.1f", loading.loadedBytes / (1024.0 * 1024.0))
                    val totalMb = String.format(Locale.US, "%.1f", loading.totalBytes / (1024.0 * 1024.0))
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.82f),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = "${loading.stageAr} ($dlMb / $totalMb م.ب)",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer
                            )
                            LinearProgressIndicator(
                                progress = { loading.progress.coerceIn(0.02f, 1f) },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(6.dp)
                                    .clip(CircleShape)
                            )
                        }
                    }
                }
                if (permissionDeniedBanner) {
                    CompactStatusStrip(
                        text = "اسمح بإذن الميكروفون لبدء التسميع الصوتي.",
                        isError = true,
                        onDismiss = { permissionDeniedBanner = false }
                    )
                }
                if (state.listening.isMicSignalFlat) {
                    CompactStatusStrip(
                        text = "الميكروفون مفتوح لكن الإشارة صامتة. تأكد من صلاحية المايك أو عدم كتمه في الجهاز.",
                        isError = false,
                        onDismiss = null
                    )
                }
                val tajweedHint = state.latestPronunciationHint
                if (tajweedHint != null && !state.isPausedOnMistake) {
                    CompactStatusStrip(
                        text = "ملاحظة تجويد في «${tajweedHint.wordDisplayText}»: ${tajweedHint.detailAr}",
                        isError = false,
                        icon = Icons.Default.RecordVoiceOver,
                        onDismiss = { tasmeeViewModel.dismissPronunciationHint() }
                    )
                }
                val errMsg = state.listening.errorMessage
                if (!errMsg.isNullOrBlank()) {
                    CompactStatusStrip(
                        text = errMsg,
                        isError = true,
                        onDismiss = { tasmeeViewModel.clearError() }
                    )
                }
            }

            // Authentic King Fahd Complex Madinah Mushaf page body
            TasmeeMushafPageBody(
                state = state,
                qcfPageData = activeQcfPageData?.takeIf { it.pageNumber == targetPage },
                basmalahQcfFont = basmalahQcfFont,
                basmalahQcfTypeface = basmalahQcfTypeface,
                quranFontWeight = quranFontWeight,
                surahNameResolver = surahNameResolver,
                onMistakeTap = { tasmeeViewModel.openMutashabihatForMistake() },
                modifier = Modifier.weight(1f)
            )

            // Immediate Mistake Freeze & Alert Card
            val activeMistake = state.mistake
            if (state.isPausedOnMistake && activeMistake != null) {
                Surface(
                    shape = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp),
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.96f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("tasmee_mistake_card")
                ) {
                    Column(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Icon(
                                    Icons.Default.ErrorOutline,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = "${activeMistake.errorType.labelAr} • ${activeMistake.surahName} (${activeMistake.ayahNumber.toArabicDigits()})",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onErrorContainer
                                )
                            }
                            Text(
                                text = "${(activeMistake.confidence * 100).toInt().toArabicDigits()}%",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.error
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "الكلمة المتوقعة:",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.8f)
                            )
                            Text(
                                text = activeMistake.expectedWord,
                                fontFamily = UthmanicHafsFontFamily,
                                style = MaterialTheme.typography.titleLarge,
                                color = MaterialTheme.colorScheme.error
                            )
                        }

                        Text(
                            text = "${activeMistake.errorDetailAr} — ${activeMistake.heardWord}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.88f)
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = {
                                    val hasMic = ContextCompat.checkSelfPermission(
                                        context,
                                        Manifest.permission.RECORD_AUDIO
                                    ) == PackageManager.PERMISSION_GRANTED
                                    if (hasMic) tasmeeViewModel.retryFromMistake()
                                    else micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                                },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.error,
                                    contentColor = MaterialTheme.colorScheme.onError
                                ),
                                modifier = Modifier
                                    .weight(1.1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("tasmee_retry_button")
                            ) {
                                Text("إعادة", maxLines = 1)
                            }
                            OutlinedButton(
                                onClick = { tasmeeViewModel.revealCurrentMistakeWordAndContinue() },
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 48.dp)
                                    .testTag("tasmee_reveal_word_button")
                            ) {
                                Icon(Icons.Default.Visibility, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("كشف", maxLines = 1)
                            }
                            OutlinedButton(
                                onClick = { tasmeeViewModel.openMutashabihatForMistake() },
                                modifier = Modifier
                                    .weight(1.2f)
                                    .heightIn(min = 48.dp)
                                    .testTag("tasmee_open_mutashabihat_button")
                            ) {
                                Icon(Icons.Default.CompareArrows, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    if (activeMistake.mutashabihatCount >= 2) "متشابهات (${activeMistake.mutashabihatCount.toArabicDigits()})" else "متشابهات",
                                    maxLines = 1
                                )
                            }
                        }
                    }
                }
            }

            // Completion summary bar
            if (state.isSessionCompleted) {
                val total = (state.totalMatchedWords + state.totalMistakes).coerceAtLeast(1)
                val accuracy = ((state.totalMatchedWords * 100f) / total).toInt().coerceIn(0, 100)
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("tasmee_completed_card")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Default.CheckCircle, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Column(modifier = Modifier.weight(1f)) {
                            Text("ملخص الجلسة", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                            Text(
                                "الدقة: ${accuracy.toArabicDigits()}% • أخطاء: ${state.totalMistakes.toArabicDigits()}",
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                        val canContinueNextSurah = (state.detectedSurahId ?: state.selectedSurahId) < 114
                        if (canContinueNextSurah && state.mode == TasmeeMode.RANGE) {
                            Button(
                                onClick = { tasmeeViewModel.continueToNextSurah() },
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("tasmee_next_surah_button")
                            ) {
                                Text("السورة التالية", maxLines = 1)
                            }
                        }
                        OutlinedButton(
                            onClick = { showSummarySheet = true },
                            modifier = Modifier.heightIn(min = 48.dp)
                        ) {
                            Text("التقرير", maxLines = 1)
                        }
                        if (!canContinueNextSurah || state.mode != TasmeeMode.RANGE) {
                            OutlinedButton(
                                onClick = { onOpenQuranPage(state.detectedPage ?: 1) },
                                modifier = Modifier.heightIn(min = 48.dp)
                            ) {
                                Text("المصحف", maxLines = 1)
                            }
                        }
                    }
                }
            }

            // Bottom microphone dock with live tracking status + waveform + timer
            Surface(
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
                tonalElevation = 4.dp,
                border = BorderStroke(0.5.dp, frameColor.copy(alpha = 0.25f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = 20.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        val statusText = when {
                            state.listening.trackingStatus == TrackingStatus.INITIALIZING_ENGINE ->
                                "جارٍ تجهيز محرك Tilawa v6 محلياً..."
                            state.listening.isListening -> {
                                val elapsed = state.listening.recordingElapsedSec
                                val mins = elapsed / 60
                                val secs = elapsed % 60
                                val secsText = if (secs < 10) "٠${secs.toArabicDigits()}" else secs.toArabicDigits()
                                val timerText = "${mins.toArabicDigits()}:$secsText"
                                val note = state.listening.statusNoteAr.ifBlank { "يتتبع التلاوة..." }
                                "$note ($timerText)"
                            }
                            state.isPausedOnMistake -> "متوقف عند الخطأ — اضغط إعادة للمتابعة"
                            state.isSessionCompleted -> "انتهت الجلسة — اضغط إعادة التسميع أو التقرير"
                            else -> "اضغط الميكروفون وابدأ التلاوة"
                        }
                        Text(
                            text = statusText,
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = if (state.listening.isSpeechDetected || state.listening.trackingStatus == TrackingStatus.VERIFYING_SUSPECTED) {
                                FontWeight.Bold
                            } else {
                                FontWeight.Normal
                            },
                            color = when (state.listening.trackingStatus) {
                                TrackingStatus.PAUSED_ON_MISTAKE -> MaterialTheme.colorScheme.error
                                TrackingStatus.VERIFYING_SUSPECTED -> extendedColors.goldAccent
                                TrackingStatus.TRACKING_LOCKED -> MaterialTheme.colorScheme.primary
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            maxLines = 2
                        )
                        if (state.listening.isListening) {
                            LiveAudioLevelBars(
                                level = state.listening.audioLevel,
                                isSpeechDetected = state.listening.isSpeechDetected
                            )
                        }
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    val pulseScale by animateFloatAsState(
                        targetValue = if (state.listening.isListening) 1f + (state.listening.audioLevel * 0.22f) else 1f,
                        animationSpec = tween(120),
                        label = "micPulse"
                    )
                    Box(contentAlignment = Alignment.Center) {
                        if (state.listening.isListening) {
                            Box(
                                modifier = Modifier
                                    .size(68.dp)
                                    .scale(pulseScale)
                                    .clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.16f))
                            )
                        }
                        Surface(
                            shape = CircleShape,
                            color = if (state.listening.isListening) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                            shadowElevation = 3.dp,
                            modifier = Modifier
                                .size(58.dp)
                                .clip(CircleShape)
                                .clickable { triggerMicAction() }
                                .testTag("tasmee_mic_button")
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                if (state.listening.isProcessingAudio) {
                                    CircularProgressIndicator(
                                        strokeWidth = 2.5.dp,
                                        color = MaterialTheme.colorScheme.onPrimary,
                                        modifier = Modifier.size(24.dp)
                                    )
                                } else {
                                    Icon(
                                        imageVector = if (state.listening.isListening) Icons.Default.Stop else Icons.Default.Mic,
                                        contentDescription = if (state.listening.isListening) "إيقاف" else "بدء التسميع",
                                        tint = if (state.listening.isListening) MaterialTheme.colorScheme.onError else MaterialTheme.colorScheme.onPrimary,
                                        modifier = Modifier.size(26.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (state.activeMutashabihat.isNotEmpty()) {
        ModalBottomSheet(
            onDismissRequest = { tasmeeViewModel.dismissMutashabihat() },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ) {
            MutashabihatSheetContent(
                entries = state.activeMutashabihat,
                onClose = { tasmeeViewModel.dismissMutashabihat() }
            )
        }
    }

    if (showModelSheet) {
        ModalBottomSheet(
            onDismissRequest = { showModelSheet = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ) {
            TilawaModelSheetContent(
                initState = initState,
                onPrepareEngine = { tasmeeViewModel.prepareEngine() },
                onClearCache = { tasmeeViewModel.clearModelCache() },
                onClose = { showModelSheet = false }
            )
        }
    }

    if (showSummarySheet) {
        ModalBottomSheet(
            onDismissRequest = { showSummarySheet = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ) {
            TasmeeMistakeHistorySheetContent(
                mistakes = state.mistakeHistory,
                matchedWords = state.totalMatchedWords,
                onClose = { showSummarySheet = false }
            )
        }
    }

    if (showSurahPicker) {
        ModalBottomSheet(
            onDismissRequest = { showSurahPicker = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ) {
            SurahPickerSheetContent(
                surahs = surahs,
                selectedSurahId = state.selectedSurahId,
                onSelect = { surah ->
                    tasmeeViewModel.selectRange(
                        surahId = surah.id,
                        fromAyah = 1,
                        toAyah = surah.ayahs.size.coerceAtMost(7).coerceAtLeast(1)
                    )
                    showSurahPicker = false
                },
                onClose = { showSurahPicker = false }
            )
        }
    }
}

@Composable
private fun CompactStatusStrip(
    text: String,
    isError: Boolean,
    icon: androidx.compose.ui.graphics.vector.ImageVector = Icons.Default.Info,
    onDismiss: (() -> Unit)?
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = if (isError) MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.82f) else MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.82f),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Icon(
                icon,
                contentDescription = null,
                tint = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.secondary,
                modifier = Modifier.size(16.dp)
            )
            Text(
                text = text,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f)
            )
            if (onDismiss != null) {
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Default.Close, contentDescription = "إغلاق", modifier = Modifier.size(16.dp))
                }
            }
        }
    }
}

@Composable
private fun LiveAudioLevelBars(
    level: Float,
    isSpeechDetected: Boolean
) {
    val activeColor = if (isSpeechDetected) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
    }
    val multipliers = listOf(0.55f, 0.9f, 1.0f, 0.8f, 0.5f)
    Row(
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .height(14.dp)
            .testTag("tasmee_audio_level_bars")
    ) {
        multipliers.forEach { mult ->
            val targetHeight = (3f + (level.coerceIn(0f, 1f) * 11f * mult)).coerceIn(3f, 14f)
            val animatedHeight by animateFloatAsState(
                targetValue = targetHeight,
                animationSpec = tween(durationMillis = 90),
                label = "levelBar"
            )
            Box(
                modifier = Modifier
                    .width(4.dp)
                    .height(animatedHeight.dp)
                    .clip(CircleShape)
                    .background(activeColor)
            )
        }
    }
}
