package org.connectbot.ui.common

import androidx.compose.runtime.Composable
import org.connectbot.Res
import org.connectbot.*
import org.jetbrains.compose.resources.stringResource

/**
 * Color data for visual identification of hosts/profiles.
 */
data class ColorOption(val englishName: String, val hexValue: String, val localizedName: String)

@Composable
fun getIconColors(): List<ColorOption> = listOf(
    ColorOption("Red", "#F44336", stringResource(Res.string.color_red)),
    ColorOption("Pink", "#E91E63", stringResource(Res.string.color_pink)),
    ColorOption("Purple", "#9C27B0", stringResource(Res.string.color_purple)),
    ColorOption("Deep Purple", "#673AB7", stringResource(Res.string.color_deep_purple)),
    ColorOption("Indigo", "#3F51B5", stringResource(Res.string.color_indigo)),
    ColorOption("Blue", "#2196F3", stringResource(Res.string.color_blue)),
    ColorOption("Light Blue", "#03A9F4", stringResource(Res.string.color_light_blue)),
    ColorOption("Cyan", "#00BCD4", stringResource(Res.string.color_cyan)),
    ColorOption("Teal", "#009688", stringResource(Res.string.color_teal)),
    ColorOption("Green", "#4CAF50", stringResource(Res.string.color_green)),
    ColorOption("Light Green", "#8BC34A", stringResource(Res.string.color_light_green)),
    ColorOption("Lime", "#CDDC39", stringResource(Res.string.color_lime)),
    ColorOption("Yellow", "#FFEB3B", stringResource(Res.string.color_yellow)),
    ColorOption("Amber", "#FFC107", stringResource(Res.string.color_amber)),
    ColorOption("Orange", "#FF9800", stringResource(Res.string.color_orange)),
    ColorOption("Gray", "#9E9E9E", stringResource(Res.string.color_gray)),
)
