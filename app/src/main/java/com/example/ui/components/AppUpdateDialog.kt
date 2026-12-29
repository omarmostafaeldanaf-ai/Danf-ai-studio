package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.InstallMobile
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.data.local.AppUpdateInfo
import com.example.ui.theme.AmiriFontFamily
import com.example.update.SmartUpdateStage
import com.example.update.formatBytesArabic

@Composable
fun AppUpdateDialog(
    updateInfo: AppUpdateInfo,
    currentVersionName: String,
    smartStage: SmartUpdateStage = SmartUpdateStage.Idle,
    onDownloadClick: () -> Unit,
    onFullApkFallbackClick: () -> Unit = onDownloadClick,
    onInstallClick: () -> Unit = {},
    onOpenBrowserClick: () -> Unit = {},
    onCancelDownloadClick: () -> Unit = {},
    onLaterClick: () -> Unit
) {
    val isBusy = smartStage is SmartUpdateStage.Downloading ||
        smartStage is SmartUpdateStage.Patching ||
        smartStage is SmartUpdateStage.Verifying

    Dialog(
        onDismissRequest = {
            if (!updateInfo.forceUpdate && !isBusy) {
                onLaterClick()
            }
        },
        properties = DialogProperties(
            dismissOnBackPress = !updateInfo.forceUpdate && !isBusy,
            dismissOnClickOutside = !updateInfo.forceUpdate && !isBusy
        )
    ) {
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.25f)),
            tonalElevation = 6.dp,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("app_update_dialog")
        ) {
            Column(
                modifier = Modifier
                    .padding(20.dp)
                    .verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(60.dp)
                        .background(MaterialTheme.colorScheme.primaryContainer, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = when (smartStage) {
                            is SmartUpdateStage.ReadyToInstall -> Icons.Default.CheckCircle
                            is SmartUpdateStage.Failed -> Icons.Default.ErrorOutline
                            else -> Icons.Default.SystemUpdate
                        },
                        contentDescription = "تحديث متاح",
                        tint = when (smartStage) {
                            is SmartUpdateStage.Failed -> MaterialTheme.colorScheme.error
                            else -> MaterialTheme.colorScheme.onPrimaryContainer
                        },
                        modifier = Modifier.size(30.dp)
                    )
                }

                Text(
                    text = if (updateInfo.forceUpdate) "تحديث هام مطلوب" else "تحديث ذكي متاح",
                    fontFamily = AmiriFontFamily,
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center
                )

                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
                    ) {
                        Text(
                            text = "v$currentVersionName",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                            contentDescription = "إلى",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = "v${updateInfo.versionName}",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary
                        )
                    }
                }

                // Download size & differential savings summary
                if (updateInfo.expectedDownloadBytes > 0L) {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = if (updateInfo.isDifferentialPatch) {
                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                        } else {
                            MaterialTheme.colorScheme.surfaceContainer
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(
                                imageVector = if (updateInfo.isDifferentialPatch) Icons.Default.Bolt else Icons.Default.Download,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp)
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = if (updateInfo.isDifferentialPatch) {
                                        "تحديث تفاضلي ذكي: ${formatBytesArabic(updateInfo.expectedDownloadBytes)}"
                                    } else {
                                        "حجم التحميل: ${formatBytesArabic(updateInfo.expectedDownloadBytes)}"
                                    },
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                if (updateInfo.isDifferentialPatch && updateInfo.fullApkSizeBytes > 0L) {
                                    val savedPct = ((updateInfo.estimatedSavedBytes * 100f) / updateInfo.fullApkSizeBytes)
                                        .toInt().coerceIn(0, 99)
                                    Text(
                                        text = "بدلاً من ${formatBytesArabic(updateInfo.fullApkSizeBytes)} — توفير $savedPct%",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary
                                    )
                                }
                            }
                        }
                    }
                }

                if (updateInfo.releaseNotes.isNotBlank() && smartStage is SmartUpdateStage.Idle) {
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = "ما الجديد في هذا الإصدار:",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                text = updateInfo.releaseNotes,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }

                // Live progress / status area
                when (smartStage) {
                    is SmartUpdateStage.Downloading -> {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                val pct = (smartStage.progress * 100f).toInt().coerceIn(0, 100)
                                Text(
                                    text = if (smartStage.isPatch) {
                                        "جارٍ تحميل ملف التحديث الصغير... $pct%"
                                    } else {
                                        "جارٍ تحميل النسخة الكاملة... $pct%"
                                    },
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                if (smartStage.fallbackNote.isNotBlank()) {
                                    Text(
                                        text = smartStage.fallbackNote,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                LinearProgressIndicator(
                                    progress = { smartStage.progress.coerceIn(0.02f, 1f) },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(8.dp)
                                        .clip(CircleShape)
                                )
                                Text(
                                    text = "${formatBytesArabic(smartStage.downloadedBytes)} / ${formatBytesArabic(smartStage.totalBytes)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                    is SmartUpdateStage.Patching -> {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = "جارٍ دمج التحديث وبناء التطبيق محلياً...",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                LinearProgressIndicator(
                                    progress = { smartStage.progress.coerceIn(0.05f, 1f) },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(8.dp)
                                        .clip(CircleShape)
                                )
                            }
                        }
                    }
                    is SmartUpdateStage.Verifying -> {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Icon(Icons.Default.Security, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                Text(
                                    text = "جارٍ التحقق من بصمة SHA-256 وشهادة التوقيع...",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }
                    is SmartUpdateStage.ReadyToInstall -> {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(14.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text(
                                    text = "تم التحقق من التحديث وهو جاهز للتثبيت",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                                if (smartStage.usedDifferentialPatch && smartStage.savedBytes > 0L) {
                                    Text(
                                        text = "تم توفير ${formatBytesArabic(smartStage.savedBytes)} بفضل التحديث التفاضلي.",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer
                                    )
                                }
                            }
                        }
                    }
                    is SmartUpdateStage.NeedsInstallPermission -> {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = "لإكمال التثبيت بأمان، يرجى السماح لتطبيق الدنف بتثبيت التحديثات من إعدادات أندرويد ثم اضغط «متابعة التثبيت».",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.padding(14.dp)
                            )
                        }
                    }
                    is SmartUpdateStage.Failed -> {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = MaterialTheme.colorScheme.errorContainer,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = smartStage.messageAr,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.padding(14.dp)
                            )
                        }
                    }
                    SmartUpdateStage.Idle -> Unit
                }

                // Action buttons
                when (smartStage) {
                    SmartUpdateStage.Idle -> {
                        Button(
                            onClick = onDownloadClick,
                            shape = CircleShape,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 50.dp)
                                .testTag("app_update_download_button")
                        ) {
                            Icon(
                                imageVector = if (updateInfo.isDifferentialPatch) Icons.Default.Bolt else Icons.Default.Download,
                                contentDescription = null,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = if (updateInfo.isDifferentialPatch) {
                                    "تحديث ذكي (${formatBytesArabic(updateInfo.expectedDownloadBytes)})"
                                } else {
                                    "تحميل التحديث"
                                },
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold
                            )
                        }
                        if (!updateInfo.forceUpdate) {
                            OutlinedButton(
                                onClick = onLaterClick,
                                shape = CircleShape,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .testTag("app_update_later_button")
                            ) {
                                Text(
                                    text = "لاحقاً",
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                    is SmartUpdateStage.Downloading,
                    is SmartUpdateStage.Patching,
                    is SmartUpdateStage.Verifying -> {
                        OutlinedButton(
                            onClick = onCancelDownloadClick,
                            shape = CircleShape,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 48.dp)
                                .testTag("app_update_cancel_button")
                        ) {
                            Text("إيقاف مؤقت / إلغاء")
                        }
                    }
                    is SmartUpdateStage.ReadyToInstall,
                    is SmartUpdateStage.NeedsInstallPermission -> {
                        Button(
                            onClick = onInstallClick,
                            shape = CircleShape,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 50.dp)
                                .testTag("app_update_install_button")
                        ) {
                            Icon(Icons.Default.InstallMobile, contentDescription = null, modifier = Modifier.size(20.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = if (smartStage is SmartUpdateStage.NeedsInstallPermission) {
                                    "السماح ومتابعة التثبيت"
                                } else {
                                    "تثبيت التحديث الآن"
                                },
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                    is SmartUpdateStage.Failed -> {
                        if (smartStage.canRetryFullApk) {
                            Button(
                                onClick = onFullApkFallbackClick,
                                shape = CircleShape,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                                    .testTag("app_update_retry_full_button")
                            ) {
                                Text("إعادة المحاولة (النسخة الكاملة)")
                            }
                        }
                        TextButton(onClick = onOpenBrowserClick) {
                            Text("فتح رابط الإصدار في المتصفح")
                        }
                        if (!updateInfo.forceUpdate) {
                            OutlinedButton(
                                onClick = onLaterClick,
                                shape = CircleShape,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 48.dp)
                            ) {
                                Text("إغلاق")
                            }
                        }
                    }
                }
            }
        }
    }
}
