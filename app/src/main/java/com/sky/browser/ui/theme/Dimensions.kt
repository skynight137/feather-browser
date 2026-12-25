package com.com.sky.browser.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.dp

object SkyDimensions {
    val SpacingMicro = 4.dp
    val SpacingSmall = 8.dp
    val SpacingMedium = 12.dp
    val SpacingStandard = 16.dp
    val SpacingLarge = 24.dp
    val SpacingExtraLarge = 32.dp

    val ControlHeightSmall = 36.dp
    val ControlHeightStandard = 44.dp
    val BottomBarHeight = 58.dp
    val FloatingDockPadding = 12.dp

    val RadiusSmall = 12.dp
    val RadiusCard = 18.dp
    val RadiusLargeCard = 22.dp
    val RadiusAddressBar = 28.dp
    val RadiusFloatingDock = 30.dp
    val RadiusPill = 32.dp
}

object SkyShapes {
    val SmallControl = RoundedCornerShape(SkyDimensions.RadiusSmall)
    val Card = RoundedCornerShape(SkyDimensions.RadiusCard)
    val LargeCard = RoundedCornerShape(SkyDimensions.RadiusLargeCard)
    val AddressBar = RoundedCornerShape(SkyDimensions.RadiusAddressBar)
    val FloatingDock = RoundedCornerShape(SkyDimensions.RadiusFloatingDock)
    val Pill = RoundedCornerShape(SkyDimensions.RadiusPill)
}
