/*
 * ConnectBot: simple, powerful, open-source SSH client for Android
 * Copyright 2025 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.connectbot.data.dao

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow
import org.connectbot.data.entity.ColorPalette
import org.connectbot.data.entity.ColorScheme

@Dao
interface ColorSchemeDao {
    @Query("SELECT * FROM color_schemes ORDER BY name ASC")
    fun observeAll(): Flow<List<ColorScheme>>

    @Query("SELECT * FROM color_schemes WHERE id = :schemeId")
    fun observeById(schemeId: Long): Flow<ColorScheme?>

    @Query("SELECT * FROM color_schemes WHERE id = :schemeId")
    suspend fun getById(schemeId: Long): ColorScheme?

    @Query("SELECT * FROM color_schemes ORDER BY name ASC")
    suspend fun getAll(): List<ColorScheme>

    @Insert
    suspend fun insert(colorScheme: ColorScheme): Long

    @Update
    suspend fun update(colorScheme: ColorScheme)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertOrUpdate(color: ColorScheme): Long

    @Delete
    suspend fun delete(colorScheme: ColorScheme)

    @Query("SELECT * FROM color_palette WHERE scheme_id = :schemeId ORDER BY color_index ASC")
    suspend fun getColors(schemeId: Long): List<ColorPalette>

    @Query("SELECT * FROM color_palette WHERE scheme_id = :schemeId ORDER BY color_index ASC")
    fun observeColors(schemeId: Long): Flow<List<ColorPalette>>

    @Query("SELECT * FROM color_palette WHERE scheme_id = :schemeId AND color_index = :colorIndex")
    suspend fun getColor(schemeId: Long, colorIndex: Int): ColorPalette?

    @Insert
    suspend fun insertColor(colorPalette: ColorPalette): Long

    @Update
    suspend fun updateColor(colorPalette: ColorPalette)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertOrUpdateColor(color: ColorPalette): Long

    @Query("DELETE FROM color_palette WHERE scheme_id = :schemeId AND color_index = :colorIndex")
    suspend fun deleteColor(schemeId: Long, colorIndex: Int)

    @Query("DELETE FROM color_palette WHERE scheme_id = :schemeId")
    suspend fun deleteAllColors(schemeId: Long)

    suspend fun clearColorsForScheme(schemeId: Long) = deleteAllColors(schemeId)

    @Query("SELECT EXISTS(SELECT 1 FROM color_schemes WHERE LOWER(name) = LOWER(:name) AND (:excludeSchemeId IS NULL OR id != :excludeSchemeId))")
    suspend fun nameExists(name: String, excludeSchemeId: Long? = null): Boolean
}
