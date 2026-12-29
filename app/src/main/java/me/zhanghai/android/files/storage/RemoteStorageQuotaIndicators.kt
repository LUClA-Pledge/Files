/*
 * Copyright (c) 2026 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.storage

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

fun RemoteStorageQuotaIndicatorStyle.isTrailingBadge(): Boolean =
    this == RemoteStorageQuotaIndicatorStyle.RING ||
        this == RemoteStorageQuotaIndicatorStyle.SPEEDOMETER_ARC

fun quotaAccentColor(
    usedRatio: Float,
    defaultColor: Color,
    errorColor: Color
): Color = when {
    usedRatio >= 0.92f -> errorColor
    usedRatio >= 0.80f -> Color(0xFFF59E0B)
    else -> defaultColor
}

@Composable
fun RemoteStorageQuotaBarIndicator(
    usedRatio: Float,
    style: RemoteStorageQuotaIndicatorStyle,
    accentColor: Color,
    trackColor: Color,
    textColor: Color,
    modifier: Modifier = Modifier
) {
    val ratio = usedRatio.coerceIn(0f, 1f)
    when (style) {
        RemoteStorageQuotaIndicatorStyle.LINEAR_BAR -> {
            Canvas(
                modifier = modifier
                    .fillMaxWidth()
                    .height(4.dp)
            ) {
                val radius = CornerRadius(size.height / 2f, size.height / 2f)
                drawRoundRect(
                    color = trackColor,
                    cornerRadius = radius
                )
                if (ratio > 0f) {
                    drawRoundRect(
                        color = accentColor,
                        size = Size(width = (size.width * ratio).coerceAtLeast(size.height), height = size.height),
                        cornerRadius = radius
                    )
                }
            }
        }
        RemoteStorageQuotaIndicatorStyle.SEGMENTED_BLOCKS -> {
            Canvas(
                modifier = modifier
                    .fillMaxWidth()
                    .height(6.dp)
            ) {
                val segments = 10
                val gapPx = 2.dp.toPx()
                val blockWidth = ((size.width - gapPx * (segments - 1)) / segments).coerceAtLeast(1f)
                val radius = CornerRadius(2.dp.toPx(), 2.dp.toPx())
                val filledExact = ratio * segments
                for (i in 0 until segments) {
                    val left = i * (blockWidth + gapPx)
                    val fraction = (filledExact - i).coerceIn(0f, 1f)
                    drawRoundRect(
                        color = trackColor,
                        topLeft = Offset(left, 0f),
                        size = Size(blockWidth, size.height),
                        cornerRadius = radius
                    )
                    if (fraction > 0f) {
                        val alpha = if (fraction >= 0.85f) 1f else 0.35f + 0.65f * fraction
                        drawRoundRect(
                            color = accentColor.copy(alpha = accentColor.alpha * alpha),
                            topLeft = Offset(left, 0f),
                            size = Size(blockWidth, size.height),
                            cornerRadius = radius
                        )
                    }
                }
            }
        }
        RemoteStorageQuotaIndicatorStyle.CAPSULE_WAVE -> {
            Row(
                modifier = modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Canvas(
                    modifier = Modifier
                        .weight(1f)
                        .height(7.dp)
                ) {
                    val radius = CornerRadius(size.height / 2f, size.height / 2f)
                    drawRoundRect(
                        color = trackColor,
                        cornerRadius = radius
                    )
                    if (ratio > 0f) {
                        val fillWidth = (size.width * ratio).coerceAtLeast(size.height)
                        drawRoundRect(
                            brush = Brush.horizontalGradient(
                                colors = listOf(
                                    accentColor.copy(alpha = 0.68f),
                                    accentColor
                                ),
                                startX = 0f,
                                endX = fillWidth
                            ),
                            size = Size(width = fillWidth, height = size.height),
                            cornerRadius = radius
                        )
                    }
                }
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = "${(ratio * 100f).roundToInt()}%",
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium
                    ),
                    color = textColor
                )
            }
        }
        RemoteStorageQuotaIndicatorStyle.RING,
        RemoteStorageQuotaIndicatorStyle.SPEEDOMETER_ARC -> Unit
    }
}

@Composable
fun RemoteStorageQuotaBadgeIndicator(
    usedRatio: Float,
    style: RemoteStorageQuotaIndicatorStyle,
    accentColor: Color,
    trackColor: Color,
    textColor: Color,
    size: Dp = 36.dp,
    modifier: Modifier = Modifier
) {
    val ratio = usedRatio.coerceIn(0f, 1f)
    val percent = (ratio * 100f).roundToInt()
    val fontSize = if (size <= 30.dp) 8.sp else 9.sp
    Box(
        modifier = modifier.size(size),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            when (style) {
                RemoteStorageQuotaIndicatorStyle.RING -> {
                    val strokePx = (if (size <= 30.dp) 2.5.dp else 3.dp).toPx()
                    val inset = strokePx / 2f
                    val arcSize = Size(this.size.width - strokePx, this.size.height - strokePx)
                    drawArc(
                        color = trackColor,
                        startAngle = 0f,
                        sweepAngle = 360f,
                        useCenter = false,
                        topLeft = Offset(inset, inset),
                        size = arcSize,
                        style = Stroke(width = strokePx, cap = StrokeCap.Round)
                    )
                    if (ratio > 0f) {
                        drawArc(
                            color = accentColor,
                            startAngle = -90f,
                            sweepAngle = 360f * ratio,
                            useCenter = false,
                            topLeft = Offset(inset, inset),
                            size = arcSize,
                            style = Stroke(width = strokePx, cap = StrokeCap.Round)
                        )
                    }
                }
                RemoteStorageQuotaIndicatorStyle.SPEEDOMETER_ARC -> {
                    val strokePx = (if (size <= 30.dp) 2.8.dp else 3.2.dp).toPx()
                    val inset = strokePx / 2f
                    val arcSize = Size(this.size.width - strokePx, this.size.height - strokePx)
                    val startAngle = 155f
                    val totalSweep = 230f
                    drawArc(
                        color = trackColor,
                        startAngle = startAngle,
                        sweepAngle = totalSweep,
                        useCenter = false,
                        topLeft = Offset(inset, inset),
                        size = arcSize,
                        style = Stroke(width = strokePx, cap = StrokeCap.Round)
                    )
                    val activeSweep = totalSweep * ratio
                    if (ratio > 0f) {
                        drawArc(
                            color = accentColor,
                            startAngle = startAngle,
                            sweepAngle = activeSweep,
                            useCenter = false,
                            topLeft = Offset(inset, inset),
                            size = arcSize,
                            style = Stroke(width = strokePx, cap = StrokeCap.Round)
                        )
                    }
                    val tipAngleRad = (startAngle + activeSweep) * PI / 180.0
                    val radius = (this.size.width - strokePx) / 2f
                    val center = Offset(this.size.width / 2f, this.size.height / 2f)
                    val tip = Offset(
                        x = center.x + (radius * cos(tipAngleRad)).toFloat(),
                        y = center.y + (radius * sin(tipAngleRad)).toFloat()
                    )
                    drawCircle(
                        color = accentColor,
                        radius = strokePx * 0.65f,
                        center = tip
                    )
                }
                else -> Unit
            }
        }
        Text(
            text = "$percent%",
            style = MaterialTheme.typography.labelSmall.copy(
                fontSize = fontSize,
                fontWeight = FontWeight.SemiBold,
                lineHeight = fontSize
            ),
            color = textColor,
            maxLines = 1
        )
    }
}
