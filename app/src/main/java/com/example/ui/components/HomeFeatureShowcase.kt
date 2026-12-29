package com.example.ui.components

import androidx.annotation.DrawableRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.Widgets
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.data.model.toArabicDigits
import com.example.ui.theme.AmiriFontFamily
import com.example.ui.theme.LocalAlDanafColors

private data class HomeBentoFeature(
    @DrawableRes val imageResId: Int,
    val contentDescription: String,
    val badgeText: String,
    val title: String,
    val subtitle: String,
    val icon: ImageVector,
    val accentColor: Color,
    val surfaceColor: Color,
    val onClick: () -> Unit,
    val testTag: String
)

@Composable
fun HomeFeatureShowcaseSection(
    downloadedSurahsCount: Int,
    muezzinName: String,
    cityName: String,
    onOpenTasmee: () -> Unit,
    onOpenOfflineDownloads: () -> Unit,
    onOpenAdhan: () -> Unit,
    onPinWidget: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isDark = LocalAlDanafColors.current.isDark
    val fontScale = LocalDensity.current.fontScale

    val tasmeeAccent = if (isDark) Color(0xFF7BE0AD) else Color(0xFF1F6A4A)
    val tasmeeSurface = if (isDark) Color(0xFF10201A) else Color(0xFFF0FAF5)

    val offlineAccent = if (isDark) Color(0xFFE7B866) else Color(0xFF9A6820)
    val offlineSurface = if (isDark) Color(0xFF1C1610) else Color(0xFFFFF9EE)

    val adhanAccent = if (isDark) Color(0xFF8CC4F7) else Color(0xFF1F5D93)
    val adhanSurface = if (isDark) Color(0xFF101A28) else Color(0xFFF1F7FD)

    val widgetAccent = if (isDark) Color(0xFF6FE0B8) else Color(0xFF116D54)
    val widgetSurface = if (isDark) Color(0xFF10201C) else Color(0xFFEFFAF6)

    val features = listOf(
        HomeBentoFeature(
            imageResId = R.drawable.img_home_banner_forest,
            contentDescription = "التسميع الذكي",
            badgeText = "بدون إنترنت",
            title = "التسميع الذكي",
            subtitle = "متابعة فورية وتنبيه للخطأ",
            icon = Icons.Default.Mic,
            accentColor = tasmeeAccent,
            surfaceColor = tasmeeSurface,
            onClick = onOpenTasmee,
            testTag = "home_tasmee_showcase_card"
        ),
        HomeBentoFeature(
            imageResId = R.drawable.img_feature_offline,
            contentDescription = "تلاوات بدون إنترنت",
            badgeText = if (downloadedSurahsCount > 0) {
                "${downloadedSurahsCount.toArabicDigits()} سورة"
            } else {
                "تحميل السور"
            },
            title = "تلاوات أوفلاين",
            subtitle = if (downloadedSurahsCount > 0) {
                "جاهزة للاستماع في أي وقت"
            } else {
                "استمع بلا شبكة أو باقة"
            },
            icon = Icons.Default.CloudDownload,
            accentColor = offlineAccent,
            surfaceColor = offlineSurface,
            onClick = onOpenOfflineDownloads,
            testTag = "home_offline_downloads_card"
        ),
        HomeBentoFeature(
            imageResId = R.drawable.img_feature_adhan,
            contentDescription = "إعدادات الصلاة والآذان",
            badgeText = cityName.substringBefore("،"),
            title = "الآذان والصلاة",
            subtitle = muezzinName.ifBlank { "الأصوات والتنبيهات" },
            icon = Icons.Default.NotificationsActive,
            accentColor = adhanAccent,
            surfaceColor = adhanSurface,
            onClick = onOpenAdhan,
            testTag = "home_adhan_card"
        ),
        HomeBentoFeature(
            imageResId = R.drawable.img_feature_widget,
            contentDescription = "ويدجت مواعيد الصلاة",
            badgeText = "للشاشة الرئيسية",
            title = "ويدجت الصلاة",
            subtitle = "المواقيت والتاريخ الهجري",
            icon = Icons.Default.Widgets,
            accentColor = widgetAccent,
            surfaceColor = widgetSurface,
            onClick = onPinWidget,
            testTag = "home_pin_widget_card"
        )
    )

    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
    ) {
        val useSingleColumn = maxWidth < 320.dp || fontScale >= 1.45f

        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Compact elegant section header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .width(3.5.dp)
                        .height(20.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary)
                )
                Text(
                    text = "خدمات التطبيق",
                    fontFamily = AmiriFontFamily,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onBackground
                )
            }

            if (useSingleColumn) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    features.forEach { feature ->
                        HomeCompactFeatureRowCard(
                            feature = feature,
                            isDark = isDark
                        )
                    }
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    features.chunked(2).forEach { rowItems ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            rowItems.forEach { feature ->
                                HomeBentoFeatureCard(
                                    feature = feature,
                                    isDark = isDark,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                            if (rowItems.size < 2) {
                                Spacer(modifier = Modifier.weight(1f))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HomeBentoFeatureCard(
    feature: HomeBentoFeature,
    isDark: Boolean,
    modifier: Modifier = Modifier
) {
    val shape = RoundedCornerShape(22.dp)
    Surface(
        shape = shape,
        color = feature.surfaceColor,
        tonalElevation = 2.dp,
        border = BorderStroke(
            width = 1.dp,
            color = feature.accentColor.copy(alpha = if (isDark) 0.34f else 0.26f)
        ),
        modifier = modifier
            .heightIn(min = 166.dp)
            .clip(shape)
            .clickable(onClick = feature.onClick)
            .testTag(feature.testTag)
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            // Sleek cropped visual strip with smooth bottom blend
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(68.dp)
            ) {
                Image(
                    painter = painterResource(id = feature.imageResId),
                    contentDescription = feature.contentDescription,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(
                            Brush.verticalGradient(
                                0f to Color(0x2E000000),
                                0.52f to feature.surfaceColor.copy(alpha = 0.25f),
                                1f to feature.surfaceColor
                            )
                        )
                )

                // Small icon badge on start
                Surface(
                    shape = CircleShape,
                    color = feature.accentColor,
                    border = BorderStroke(1.5.dp, feature.surfaceColor),
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(start = 10.dp, bottom = 2.dp)
                        .size(34.dp)
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = feature.icon,
                            contentDescription = null,
                            tint = if (isDark) Color(0xFF0E1311) else Color.White,
                            modifier = Modifier.size(17.dp)
                        )
                    }
                }

                // Minimal translucent pill on top-end
                Surface(
                    shape = CircleShape,
                    color = Color(0xB80E1513),
                    border = BorderStroke(0.6.dp, Color(0x45FFFFFF)),
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(8.dp)
                ) {
                    Text(
                        text = feature.badgeText,
                        style = MaterialTheme.typography.labelSmall,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                    )
                }
            }

            // Tight, balanced text body
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 12.dp, top = 6.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = feature.title,
                        fontFamily = AmiriFontFamily,
                        fontSize = 18.sp,
                        lineHeight = 22.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = null,
                        tint = feature.accentColor,
                        modifier = Modifier.size(15.dp)
                    )
                }
                Text(
                    text = feature.subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    fontSize = 11.5.sp,
                    lineHeight = 16.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun HomeCompactFeatureRowCard(
    feature: HomeBentoFeature,
    isDark: Boolean
) {
    val shape = RoundedCornerShape(20.dp)
    Surface(
        shape = shape,
        color = feature.surfaceColor,
        tonalElevation = 2.dp,
        border = BorderStroke(1.dp, feature.accentColor.copy(alpha = if (isDark) 0.34f else 0.26f)),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 76.dp)
            .clip(shape)
            .clickable(onClick = feature.onClick)
            .testTag(feature.testTag)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .clip(RoundedCornerShape(14.dp))
            ) {
                Image(
                    painter = painterResource(id = feature.imageResId),
                    contentDescription = feature.contentDescription,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0x55000000)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = feature.icon,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = feature.title,
                    fontFamily = AmiriFontFamily,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "${feature.subtitle} • ${feature.badgeText}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Icon(
                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = null,
                tint = feature.accentColor,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}
