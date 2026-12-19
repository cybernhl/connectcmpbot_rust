/*
 * ConnectBot Terminal
 * Copyright 2025 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package org.connectbot.terminal

import androidx.compose.ui.graphics.Color

/**
 * Efficient color cache to prevent allocating Color objects on every frame.
 */
internal object ColorCache {
    // Pre-computed 256-color xterm palette
    private val paletteCache = Array(256) { i ->
        when {
            i < 16 -> standardAnsiColor(i)
            i < 232 -> rgb6Color(i - 16)
            else -> grayscaleColor(i - 232)
        }
    }

    // Pre-computed RGB values for fast palette lookup
    private val paletteRgb = IntArray(256) { i ->
        val c = paletteCache[i]
        ((c.red * 255).toInt() shl 16) or ((c.green * 255).toInt() shl 8) or (c.blue * 255).toInt()
    }

    // Custom color cache - using a simple map for now to stay common-compatible
    // In a real KMP project, you might use a multiplatform atomic/concurrent map
    private val customColorCache = mutableMapOf<Int, Color>()
    private val maxCustomColors = 1024

    /**
     * Get a cached Color object for the given RGB values.
     */
    fun get(r: Int, g: Int, b: Int): Color {
        val key = (r shl 16) or (g shl 8) or b

        val paletteIndex = findPaletteIndex(key)
        if (paletteIndex >= 0) {
            return paletteCache[paletteIndex]
        }

        val existing = customColorCache[key]
        if (existing != null) {
            return existing
        }

        val newColor = Color(r, g, b)
        if (customColorCache.size < maxCustomColors) {
            customColorCache[key] = newColor
        }
        return newColor
    }

    private fun findPaletteIndex(rgb: Int): Int {
        val r = (rgb shr 16) and 0xFF
        val g = (rgb shr 8) and 0xFF
        val b = rgb and 0xFF

        if (r % 51 == 0 && g % 51 == 0 && b % 51 == 0) {
            val rIdx = r / 51
            val gIdx = g / 51
            val bIdx = b / 51
            if (rIdx in 0..5 && gIdx in 0..5 && bIdx in 0..5) {
                return 16 + (rIdx * 36 + gIdx * 6 + bIdx)
            }
        }

        if (r == g && g == b && r >= 8 && r <= 238) {
            val grayIdx = (r - 8) / 10
            if (grayIdx in 0..23) {
                val expectedGray = 8 + grayIdx * 10
                if (r == expectedGray) {
                    return 232 + grayIdx
                }
            }
        }

        for (i in 0 until 16) {
            if (paletteRgb[i] == rgb) return i
        }

        return -1
    }

    private fun standardAnsiColor(i: Int): Color = when (i) {
        0 -> Color(0, 0, 0)
        1 -> Color(205, 0, 0)
        2 -> Color(0, 205, 0)
        3 -> Color(205, 205, 0)
        4 -> Color(0, 0, 238)
        5 -> Color(205, 0, 205)
        6 -> Color(0, 205, 205)
        7 -> Color(229, 229, 229)
        8 -> Color(127, 127, 127)
        9 -> Color(255, 0, 0)
        10 -> Color(0, 255, 0)
        11 -> Color(255, 255, 0)
        12 -> Color(92, 92, 255)
        13 -> Color(255, 0, 255)
        14 -> Color(0, 255, 255)
        15 -> Color(255, 255, 255)
        else -> Color.White
    }

    private fun rgb6Color(offset: Int): Color {
        val r = (offset / 36) * 51
        val g = ((offset / 6) % 6) * 51
        val b = (offset % 6) * 51
        return Color(r, g, b)
    }

    private fun grayscaleColor(offset: Int): Color {
        val gray = 8 + offset * 10
        return Color(gray, gray, gray)
    }
}
