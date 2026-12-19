package org.connectbot.data.repository

import kotlinx.coroutines.flow.Flow
import org.connectbot.data.entity.ColorScheme

interface ColorSchemeRepository {
    suspend fun getAllSchemes(): List<ColorScheme>
    fun observeAllSchemes(): Flow<List<ColorScheme>>
    fun observeScheme(schemeId: Long): Flow<ColorScheme?>
    fun observeSchemeColors(schemeId: Long): Flow<IntArray>
    fun observeSchemeDefaults(schemeId: Long): Flow<Pair<Int, Int>>
    suspend fun getSchemeColors(schemeId: Long): IntArray
    suspend fun getSchemeDefaults(schemeId: Long): Pair<Int, Int>
    suspend fun setColorForScheme(schemeId: Long, colorIndex: Int, colorValue: Int)
    suspend fun setDefaultColorsForScheme(schemeId: Long, foregroundColorIndex: Int, backgroundColorIndex: Int)
    suspend fun resetSchemeToDefaults(schemeId: Long)
    suspend fun createCustomScheme(name: String, description: String = "", basedOnSchemeId: Long = -1L): Long
    suspend fun duplicateScheme(sourceSchemeId: Long, newName: String): Long
    suspend fun renameScheme(schemeId: Long, newName: String, newDescription: String = ""): Boolean
    suspend fun deleteCustomScheme(schemeId: Long)
    suspend fun schemeNameExists(name: String, excludeSchemeId: Long? = null): Boolean
}
