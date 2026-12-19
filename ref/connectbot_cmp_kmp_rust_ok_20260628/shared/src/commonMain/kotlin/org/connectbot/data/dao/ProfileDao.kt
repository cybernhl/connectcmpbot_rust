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
import org.connectbot.data.entity.Profile

@Dao
interface ProfileDao {
    @Query("SELECT * FROM profiles ORDER BY name ASC")
    fun observeAll(): Flow<List<Profile>>

    @Query("SELECT * FROM profiles WHERE id = :profileId")
    fun observeById(profileId: Long): Flow<Profile?>

    @Query("SELECT * FROM profiles WHERE id = :profileId")
    suspend fun getById(profileId: Long): Profile?

    @Query("SELECT * FROM profiles ORDER BY name ASC")
    suspend fun getAll(): List<Profile>

    @Query("SELECT * FROM profiles WHERE id = 1")
    suspend fun getDefault(): Profile?

    @Insert
    suspend fun insert(profile: Profile): Long

    @Update
    suspend fun update(profile: Profile)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertOrUpdate(profile: Profile): Long

    @Delete
    suspend fun delete(profile: Profile)

    @Query("DELETE FROM profiles WHERE id = :profileId")
    suspend fun deleteById(profileId: Long): Int

    @Query("SELECT EXISTS(SELECT 1 FROM profiles WHERE LOWER(name) = LOWER(:name) AND (:excludeProfileId IS NULL OR id != :excludeProfileId))")
    suspend fun nameExists(name: String, excludeProfileId: Long? = null): Boolean

    @Query("SELECT COUNT(*) FROM hosts WHERE profile_id = :profileId")
    suspend fun getHostsUsingProfile(profileId: Long): Int
}
