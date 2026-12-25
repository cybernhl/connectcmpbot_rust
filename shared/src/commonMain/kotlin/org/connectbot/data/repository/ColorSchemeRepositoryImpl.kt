package org.connectbot.data.repository

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import org.connectbot.data.ColorSchemePresets
import org.connectbot.data.ConnectBotDatabase
import org.connectbot.data.entity.ColorPalette
import org.connectbot.data.entity.ColorScheme
import org.connectbot.util.HostConstants

class ColorSchemeRepositoryImpl(
    private val database: ConnectBotDatabase
) : ColorSchemeRepository {
    private val colorSchemeDao = database.colorSchemeDao()

    override suspend fun getAllSchemes(): List<ColorScheme> {
        val schemes = mutableListOf<ColorScheme>()
        ColorSchemePresets.builtInSchemes.forEachIndexed { index, preset ->
            schemes.add(ColorScheme(id = -(index + 1L), name = preset.name, isBuiltIn = true, description = preset.description))
        }
        schemes.addAll(colorSchemeDao.getAll())
        return schemes
    }

    override fun observeAllSchemes(): Flow<List<ColorScheme>> = colorSchemeDao.observeAll().map { userSchemes ->
        val schemes = mutableListOf<ColorScheme>()
        ColorSchemePresets.builtInSchemes.forEachIndexed { index, preset ->
            schemes.add(ColorScheme(id = -(index + 1L), name = preset.name, isBuiltIn = true, description = preset.description))
        }
        schemes.addAll(userSchemes)
        schemes
    }

    override fun observeScheme(schemeId: Long): Flow<ColorScheme?> = if (schemeId < 0) {
        val presetIndex = -(schemeId + 1).toInt()
        if (presetIndex < 0 || presetIndex >= ColorSchemePresets.builtInSchemes.size) {
            flowOf(null)
        } else {
            val preset = ColorSchemePresets.builtInSchemes[presetIndex]
            flowOf(ColorScheme(id = schemeId, name = preset.name, isBuiltIn = true, description = preset.description))
        }
    } else {
        colorSchemeDao.observeById(schemeId)
    }

    override fun observeSchemeColors(schemeId: Long): Flow<IntArray> = if (schemeId < 0) {
        val presetIndex = (-(schemeId + 1).toInt()).coerceIn(0, ColorSchemePresets.builtInSchemes.size - 1)
        flowOf(ColorSchemePresets.builtInSchemes[presetIndex].colors.copyOf())
    } else {
        colorSchemeDao.observeColors(schemeId).map { paletteEntries ->
            val colors = ColorSchemePresets.default.colors.copyOf()
            paletteEntries.forEach { entry ->
                if (entry.colorIndex in 0..15) colors[entry.colorIndex] = entry.color
            }
            colors
        }
    }

    override fun observeSchemeDefaults(schemeId: Long): Flow<Pair<Int, Int>> = if (schemeId < 0) {
        val presetIndex = (-(schemeId + 1).toInt()).coerceIn(0, ColorSchemePresets.builtInSchemes.size - 1)
        val preset = ColorSchemePresets.builtInSchemes[presetIndex]
        flowOf(Pair(preset.defaultFg, preset.defaultBg))
    } else {
        colorSchemeDao.observeById(schemeId).map { scheme ->
            Pair(
                scheme?.foreground ?: ColorSchemePresets.default.defaultFg,
                scheme?.background ?: ColorSchemePresets.default.defaultBg
            )
        }
    }

    override suspend fun getSchemeColors(schemeId: Long): IntArray = when {
        schemeId < 0 -> {
            val presetIndex = (-(schemeId + 1).toInt()).coerceIn(0, ColorSchemePresets.builtInSchemes.size - 1)
            ColorSchemePresets.builtInSchemes[presetIndex].colors.copyOf()
        }
        else -> {
            val colors = ColorSchemePresets.default.colors.copyOf()
            colorSchemeDao.getColors(schemeId).forEach { colors[it.colorIndex] = it.color }
            colors
        }
    }

    override suspend fun getSchemeDefaults(schemeId: Long): Pair<Int, Int> = when {
        schemeId < 0 -> {
            val presetIndex = (-(schemeId + 1).toInt()).coerceIn(0, ColorSchemePresets.builtInSchemes.size - 1)
            val preset = ColorSchemePresets.builtInSchemes[presetIndex]
            Pair(preset.defaultFg, preset.defaultBg)
        }
        else -> {
            val scheme = colorSchemeDao.getById(schemeId)
            Pair(
                scheme?.foreground ?: ColorSchemePresets.default.defaultFg,
                scheme?.background ?: ColorSchemePresets.default.defaultBg
            )
        }
    }

    override suspend fun setColorForScheme(schemeId: Long, colorIndex: Int, colorValue: Int) {
        colorSchemeDao.insertOrUpdateColor(ColorPalette(schemeId = schemeId, colorIndex = colorIndex, color = colorValue))
    }

    override suspend fun setDefaultColorsForScheme(schemeId: Long, foregroundColorIndex: Int, backgroundColorIndex: Int) {
        val scheme = colorSchemeDao.getById(schemeId)
        if (scheme != null) {
            colorSchemeDao.update(scheme.copy(foreground = foregroundColorIndex, background = backgroundColorIndex))
        }
    }

    override suspend fun resetSchemeToDefaults(schemeId: Long) {
        if (schemeId >= 0) {
            colorSchemeDao.clearColorsForScheme(schemeId)
            val scheme = colorSchemeDao.getById(schemeId)
            if (scheme != null) {
                colorSchemeDao.update(scheme.copy(foreground = HostConstants.DEFAULT_FG_COLOR, background = HostConstants.DEFAULT_BG_COLOR))
            }
        }
    }

    override suspend fun createCustomScheme(name: String, description: String, basedOnSchemeId: Long): Long {
        val sourcePalette = getSchemeColors(basedOnSchemeId)
        val sourceDefaults = getSchemeDefaults(basedOnSchemeId)
        val newSchemeId = colorSchemeDao.insert(ColorScheme(id = 0, name = name, description = description, isBuiltIn = false, foreground = sourceDefaults.first, background = sourceDefaults.second))
        sourcePalette.forEachIndexed { index, color ->
            colorSchemeDao.insertOrUpdateColor(ColorPalette(schemeId = newSchemeId, colorIndex = index, color = color))
        }
        return newSchemeId
    }

    override suspend fun duplicateScheme(sourceSchemeId: Long, newName: String): Long =
        createCustomScheme(name = newName, description = "", basedOnSchemeId = sourceSchemeId)

    override suspend fun renameScheme(schemeId: Long, newName: String, newDescription: String): Boolean {
        if (schemeId <= 0) return false
        val scheme = colorSchemeDao.getById(schemeId) ?: return false
        colorSchemeDao.update(scheme.copy(name = newName, description = newDescription))
        return true
    }

    override suspend fun deleteCustomScheme(schemeId: Long) {
        if (schemeId > 0) {
            colorSchemeDao.clearColorsForScheme(schemeId)
            val scheme = colorSchemeDao.getById(schemeId)
            if (scheme != null) colorSchemeDao.delete(scheme)
        }
    }

    override suspend fun schemeNameExists(name: String, excludeSchemeId: Long?): Boolean {
        if (ColorSchemePresets.builtInSchemes.any { it.name.equals(name, ignoreCase = true) }) {
            return !(excludeSchemeId != null && excludeSchemeId < 0)
        }
        return colorSchemeDao.nameExists(name, excludeSchemeId)
    }
}
