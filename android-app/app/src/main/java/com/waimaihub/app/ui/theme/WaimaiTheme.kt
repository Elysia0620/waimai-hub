package com.waimaihub.app.ui.theme

import android.app.Activity
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat

/**
 * 暖白精算 · 活力柑橘 Design System（WaimaiHub v1.1）
 * 以高对比轻盈白卡、稳定等宽数字与三平台识别色构建外卖比价专用视觉语言。
 */
object WaimaiColors {
    // 背景与表面层级
    val BgCanvas = Color(0xFFF6F7F9)
    val BgHeader = Color(0xFFFFFFFF)
    val SurfaceCard = Color(0xFFFFFFFF)
    val SurfaceSubtle = Color(0xFFF1F3F6)
    val SurfaceElevated = Color(0xFFFAFBFD)
    val RailBg = Color(0xFFF4F5F8)

    // 主品牌色：活力柑橘
    val BrandOrange = Color(0xFFFF5A1F)
    val BrandOrangeDark = Color(0xFFE0450E)
    val BrandOrangeSoft = Color(0xFFFFF1EB)
    val BrandOrangeBorder = Color(0xFFFFD0BC)

    // 省钱 / 最低价：翡翠绿
    val DealGreen = Color(0xFF0A8754)
    val DealGreenDark = Color(0xFF066940)
    val DealGreenSoft = Color(0xFFE8F7F0)
    val DealGreenBorder = Color(0xFFB3E6CF)

    // AI / DeepSeek 点缀：星耀靛蓝
    val AiIndigo = Color(0xFF4F46E5)
    val AiIndigoSoft = Color(0xFFEEF2FF)

    // 警示与错误
    val WarnAmber = Color(0xFFD97706)
    val WarnAmberSoft = Color(0xFFFEF3C7)
    val WarnAmberBorder = Color(0xFFFDE68A)
    val ErrorRed = Color(0xFFDC2626)
    val ErrorRedSoft = Color(0xFFFEE2E2)

    // 三大外卖平台品牌色
    val MeituanYellow = Color(0xFFFFC300)
    val MeituanText = Color(0xFF7A5300)
    val MeituanSoft = Color(0xFFFFF8DB)

    val ElemeBlue = Color(0xFF0091FF)
    val ElemeText = Color(0xFF0062B8)
    val ElemeSoft = Color(0xFFE8F4FF)

    val JdRed = Color(0xFFE1251B)
    val JdText = Color(0xFFB31912)
    val JdSoft = Color(0xFFFFECEB)

    // 文字与边框
    val TextPrimary = Color(0xFF141821)
    val TextSecondary = Color(0xFF525C6E)
    val TextTertiary = Color(0xFF8B95A5)
    val BorderHairline = Color(0xFFE6EAF0)
    val BorderStrong = Color(0xFFD3DAE4)
    val Scrim = Color(0x880E1320)

    // 购物车深墨色胶囊底
    val CartBarDark = Color(0xFF1B202C)
}

data class PlatformBrand(
    val code: String,
    val cnName: String,
    val shortTag: String,
    val accent: Color,
    val container: Color,
    val onContainer: Color
)

object PlatformBrands {
    val Meituan = PlatformBrand(
        code = "meituan",
        cnName = "美团",
        shortTag = "美",
        accent = WaimaiColors.MeituanYellow,
        container = WaimaiColors.MeituanSoft,
        onContainer = WaimaiColors.MeituanText
    )
    val Eleme = PlatformBrand(
        code = "eleme",
        cnName = "饿了么",
        shortTag = "饿",
        accent = WaimaiColors.ElemeBlue,
        container = WaimaiColors.ElemeSoft,
        onContainer = WaimaiColors.ElemeText
    )
    val Jd = PlatformBrand(
        code = "jd",
        cnName = "京东",
        shortTag = "京",
        accent = WaimaiColors.JdRed,
        container = WaimaiColors.JdSoft,
        onContainer = WaimaiColors.JdText
    )

    fun of(code: String): PlatformBrand = when (code) {
        "meituan" -> Meituan
        "eleme" -> Eleme
        else -> Jd
    }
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
    outlineVariant = WaimaiColors.BorderStrong,
    error = WaimaiColors.ErrorRed,
    onError = Color.White
)

private val WaimaiTypography = Typography(
    headlineLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.ExtraBold,
        fontSize = 28.sp,
        lineHeight = 34.sp,
        letterSpacing = (-0.5).sp,
        fontFeatureSettings = "tnum"
    ),
    headlineMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 21.sp,
        lineHeight = 27.sp,
        letterSpacing = (-0.3).sp
    ),
    titleLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 17.sp,
        lineHeight = 23.sp
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 15.sp,
        lineHeight = 21.sp
    ),
    titleSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 13.5.sp,
        lineHeight = 19.sp
    ),
    bodyLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 14.5.sp,
        lineHeight = 20.sp
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 13.sp,
        lineHeight = 18.sp
    ),
    bodySmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 11.5.sp,
        lineHeight = 16.sp
    ),
    labelLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 13.sp,
        lineHeight = 17.sp
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 11.5.sp,
        lineHeight = 15.sp,
        fontFeatureSettings = "tnum"
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 10.5.sp,
        lineHeight = 13.sp,
        fontFeatureSettings = "tnum"
    )
)

private val WaimaiShapes = Shapes(
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(18.dp),
    extraLarge = RoundedCornerShape(24.dp)
)

@Composable
fun WaimaiHubTheme(content: @Composable () -> Unit) {
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window
            if (window != null) {
                window.statusBarColor = Color.Transparent.toArgb()
                window.navigationBarColor = Color.Transparent.toArgb()
                val controller = WindowCompat.getInsetsController(window, view)
                controller.isAppearanceLightStatusBars = true
                controller.isAppearanceLightNavigationBars = true
            }
        }
    }

    MaterialTheme(
        colorScheme = WaimaiLightColorScheme,
        typography = WaimaiTypography,
        shapes = WaimaiShapes,
        content = content
    )
}
