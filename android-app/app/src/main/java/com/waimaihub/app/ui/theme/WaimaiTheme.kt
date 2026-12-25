package com.waimaihub.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.shape.RoundedCornerShape

object WaimaiColors {
    // 核心浅色消费级画布
    val BgCanvas = Color(0xFFF5F6FA)
    val SurfaceCard = Color(0xFFFFFFFF)
    val SurfaceSubtle = Color(0xFFF0F2F7)
    val SurfaceMuted = Color(0xFFE8ECF4)
    val BorderHairline = Color(0xFFE6EAF2)
    val BorderSoft = Color(0xFFEDF0F7)

    // 文字墨色层级
    val TextPrimary = Color(0xFF141824)
    val TextSecondary = Color(0xFF5A6578)
    val TextTertiary = Color(0xFF8C97AA)

    // 品牌主强调色（外卖活力暖橙）
    val BrandOrange = Color(0xFFFF5A1F)
    val BrandOrangeDark = Color(0xFFE0450E)
    val BrandOrangeSoft = Color(0xFFFFF1EB)
    val BrandOrangeBorder = Color(0xFFFFD6C5)

    // 最省/成功语义（翡翠绿）
    val DealGreen = Color(0xFF0EA567)
    val DealGreenDark = Color(0xFF077346)
    val DealGreenSoft = Color(0xFFE9FAF2)
    val DealGreenBorder = Color(0xFFB7EED4)

    // 警告/凑单/风控提示（暖琥珀）
    val WarnAmber = Color(0xFFD97706)
    val WarnAmberDark = Color(0xFF92400E)
    val WarnAmberSoft = Color(0xFFFFF7E6)
    val WarnAmberBorder = Color(0xFFFDE1A9)

    // 错误语义
    val ErrorRed = Color(0xFFDC2626)
    val ErrorRedSoft = Color(0xFFFEF2F2)

    // AI 辅助对齐紫蓝
    val AiIndigo = Color(0xFF4F46E5)
    val AiIndigoSoft = Color(0xFFEEF2FF)

    // 深色悬浮购物袋底座
    val DockDark = Color(0xFF1A1F2E)
    val DockDarkSubtle = Color(0xFF2B3246)
}

data class PlatformStyle(
    val code: String,
    val cnName: String,
    val shortName: String,
    val accent: Color,
    val onAccent: Color,
    val container: Color,
    val onContainer: Color,
    val border: Color
)

object PlatformBrands {
    val meituan = PlatformStyle(
        code = "meituan",
        cnName = "美团外卖",
        shortName = "美团",
        accent = Color(0xFFFFB000),
        onAccent = Color(0xFF2B1C00),
        container = Color(0xFFFFF8E1),
        onContainer = Color(0xFF8A5600),
        border = Color(0xFFFFE082)
    )

    val eleme = PlatformStyle(
        code = "eleme",
        cnName = "饿了么",
        shortName = "饿了么",
        accent = Color(0xFF0099FF),
        onAccent = Color(0xFFFFFFFF),
        container = Color(0xFFE8F6FF),
        onContainer = Color(0xFF005EA8),
        border = Color(0xFFB3E0FF)
    )

    val jd = PlatformStyle(
        code = "jd",
        cnName = "京东秒送",
        shortName = "京东",
        accent = Color(0xFFE1251B),
        onAccent = Color(0xFFFFFFFF),
        container = Color(0xFFFFECEB),
        onContainer = Color(0xFFB31910),
        border = Color(0xFFFFC4C0)
    )

    private val fallback = PlatformStyle(
        code = "other",
        cnName = "其他",
        shortName = "其他",
        accent = Color(0xFF64748B),
        onAccent = Color(0xFFFFFFFF),
        container = Color(0xFFF1F5F9),
        onContainer = Color(0xFF334155),
        border = Color(0xFFCBD5E1)
    )

    fun of(code: String): PlatformStyle = when (code) {
        "meituan" -> meituan
        "eleme" -> eleme
        "jd" -> jd
        else -> fallback.copy(code = code, cnName = code, shortName = code)
    }

    val all = listOf(meituan, eleme, jd)
}

private val WaimaiLightColorScheme = lightColorScheme(
    primary = WaimaiColors.BrandOrange,
    onPrimary = Color.White,
    primaryContainer = WaimaiColors.BrandOrangeSoft,
    onPrimaryContainer = WaimaiColors.BrandOrangeDark,
    secondary = WaimaiColors.DealGreen,
    onSecondary = Color.White,
    secondaryContainer = WaimaiColors.DealGreenSoft,
    onSecondaryContainer = WaimaiColors.DealGreenDark,
    tertiary = WaimaiColors.AiIndigo,
    onTertiary = Color.White,
    tertiaryContainer = WaimaiColors.AiIndigoSoft,
    onTertiaryContainer = WaimaiColors.AiIndigo,
    background = WaimaiColors.BgCanvas,
    onBackground = WaimaiColors.TextPrimary,
    surface = WaimaiColors.SurfaceCard,
    onSurface = WaimaiColors.TextPrimary,
    surfaceVariant = WaimaiColors.SurfaceSubtle,
    onSurfaceVariant = WaimaiColors.TextSecondary,
    outline = WaimaiColors.BorderHairline,
    outlineVariant = WaimaiColors.BorderSoft,
    error = WaimaiColors.ErrorRed,
    errorContainer = WaimaiColors.ErrorRedSoft,
    onErrorContainer = WaimaiColors.ErrorRed
)

private val WaimaiTypography = Typography(
    headlineMedium = TextStyle(
        fontSize = 24.sp,
        lineHeight = 30.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = (-0.4).sp
    ),
    headlineSmall = TextStyle(
        fontSize = 20.sp,
        lineHeight = 26.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = (-0.2).sp
    ),
    titleLarge = TextStyle(
        fontSize = 18.sp,
        lineHeight = 24.sp,
        fontWeight = FontWeight.Bold
    ),
    titleMedium = TextStyle(
        fontSize = 16.sp,
        lineHeight = 22.sp,
        fontWeight = FontWeight.SemiBold
    ),
    titleSmall = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.SemiBold
    ),
    bodyLarge = TextStyle(
        fontSize = 15.sp,
        lineHeight = 22.sp,
        fontWeight = FontWeight.Normal
    ),
    bodyMedium = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.Normal
    ),
    bodySmall = TextStyle(
        fontSize = 12.sp,
        lineHeight = 17.sp,
        fontWeight = FontWeight.Normal
    ),
    labelLarge = TextStyle(
        fontSize = 14.sp,
        lineHeight = 18.sp,
        fontWeight = FontWeight.SemiBold
    ),
    labelMedium = TextStyle(
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Medium
    ),
    labelSmall = TextStyle(
        fontSize = 11.sp,
        lineHeight = 14.sp,
        fontWeight = FontWeight.Medium
    )
)

private val WaimaiShapes = Shapes(
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(18.dp),
    extraLarge = RoundedCornerShape(24.dp)
)

@Composable
fun WaimaiHubTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = WaimaiLightColorScheme,
        typography = WaimaiTypography,
        shapes = WaimaiShapes,
        content = content
    )
}
