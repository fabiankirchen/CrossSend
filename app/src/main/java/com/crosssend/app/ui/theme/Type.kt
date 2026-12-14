package com.crosssend.app.ui.theme

import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Typography
import androidx.compose.ui.text.font.DeviceFontFamilyName
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight

private val GoogleSansDisplayName = DeviceFontFamilyName("google-sans")
private val GoogleSansTextName = DeviceFontFamilyName("google-sans-text")

val GoogleSansDisplayFamily = FontFamily(
    Font(GoogleSansDisplayName, weight = FontWeight.Normal),
    Font(GoogleSansDisplayName, weight = FontWeight.Medium),
    Font(GoogleSansDisplayName, weight = FontWeight.SemiBold),
    Font(GoogleSansDisplayName, weight = FontWeight.Bold),
    Font(GoogleSansTextName, weight = FontWeight.Normal),
    Font(GoogleSansTextName, weight = FontWeight.Medium),
    Font(GoogleSansTextName, weight = FontWeight.SemiBold),
    Font(GoogleSansTextName, weight = FontWeight.Bold)
)

val GoogleSansTextFamily = FontFamily(
    Font(GoogleSansTextName, weight = FontWeight.Normal),
    Font(GoogleSansTextName, weight = FontWeight.Medium),
    Font(GoogleSansTextName, weight = FontWeight.SemiBold),
    Font(GoogleSansTextName, weight = FontWeight.Bold),
    Font(GoogleSansDisplayName, weight = FontWeight.Normal),
    Font(GoogleSansDisplayName, weight = FontWeight.Medium),
    Font(GoogleSansDisplayName, weight = FontWeight.SemiBold),
    Font(GoogleSansDisplayName, weight = FontWeight.Bold)
)

private val BaseTypography = Typography()

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
val Typography: Typography = BaseTypography.copy(
    displayLarge = BaseTypography.displayLarge.copy(fontFamily = GoogleSansDisplayFamily),
    displayMedium = BaseTypography.displayMedium.copy(fontFamily = GoogleSansDisplayFamily),
    displaySmall = BaseTypography.displaySmall.copy(fontFamily = GoogleSansDisplayFamily),
    headlineLarge = BaseTypography.headlineLarge.copy(fontFamily = GoogleSansDisplayFamily),
    headlineMedium = BaseTypography.headlineMedium.copy(fontFamily = GoogleSansDisplayFamily),
    headlineSmall = BaseTypography.headlineSmall.copy(fontFamily = GoogleSansDisplayFamily),
    titleLarge = BaseTypography.titleLarge.copy(fontFamily = GoogleSansDisplayFamily),
    titleMedium = BaseTypography.titleMedium.copy(fontFamily = GoogleSansDisplayFamily),
    titleSmall = BaseTypography.titleSmall.copy(fontFamily = GoogleSansDisplayFamily),
    bodyLarge = BaseTypography.bodyLarge.copy(fontFamily = GoogleSansTextFamily),
    bodyMedium = BaseTypography.bodyMedium.copy(fontFamily = GoogleSansTextFamily),
    bodySmall = BaseTypography.bodySmall.copy(fontFamily = GoogleSansTextFamily),
    labelLarge = BaseTypography.labelLarge.copy(fontFamily = GoogleSansTextFamily),
    labelMedium = BaseTypography.labelMedium.copy(fontFamily = GoogleSansTextFamily),
    labelSmall = BaseTypography.labelSmall.copy(fontFamily = GoogleSansTextFamily),
    displayLargeEmphasized = BaseTypography.displayLargeEmphasized.copy(fontFamily = GoogleSansDisplayFamily),
    displayMediumEmphasized = BaseTypography.displayMediumEmphasized.copy(fontFamily = GoogleSansDisplayFamily),
    displaySmallEmphasized = BaseTypography.displaySmallEmphasized.copy(fontFamily = GoogleSansDisplayFamily),
    headlineLargeEmphasized = BaseTypography.headlineLargeEmphasized.copy(fontFamily = GoogleSansDisplayFamily),
    headlineMediumEmphasized = BaseTypography.headlineMediumEmphasized.copy(fontFamily = GoogleSansDisplayFamily),
    headlineSmallEmphasized = BaseTypography.headlineSmallEmphasized.copy(fontFamily = GoogleSansDisplayFamily),
    titleLargeEmphasized = BaseTypography.titleLargeEmphasized.copy(fontFamily = GoogleSansDisplayFamily),
    titleMediumEmphasized = BaseTypography.titleMediumEmphasized.copy(fontFamily = GoogleSansDisplayFamily),
    titleSmallEmphasized = BaseTypography.titleSmallEmphasized.copy(fontFamily = GoogleSansDisplayFamily),
    bodyLargeEmphasized = BaseTypography.bodyLargeEmphasized.copy(fontFamily = GoogleSansTextFamily),
    bodyMediumEmphasized = BaseTypography.bodyMediumEmphasized.copy(fontFamily = GoogleSansTextFamily),
    bodySmallEmphasized = BaseTypography.bodySmallEmphasized.copy(fontFamily = GoogleSansTextFamily),
    labelLargeEmphasized = BaseTypography.labelLargeEmphasized.copy(fontFamily = GoogleSansTextFamily),
    labelMediumEmphasized = BaseTypography.labelMediumEmphasized.copy(fontFamily = GoogleSansTextFamily),
    labelSmallEmphasized = BaseTypography.labelSmallEmphasized.copy(fontFamily = GoogleSansTextFamily)
)
