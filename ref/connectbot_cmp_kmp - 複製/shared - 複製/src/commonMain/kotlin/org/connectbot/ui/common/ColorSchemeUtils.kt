package org.connectbot.ui.common

import org.connectbot.data.entity.ColorScheme

fun getLocalizedColorSchemeDescription(scheme: ColorScheme): String {
    return scheme.description ?: ""
}
