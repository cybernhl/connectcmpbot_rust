/*
 * ConnectBot: simple, powerful, open-source SSH client for Android
 * Copyright 2025-2026 Kenny Root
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
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow
import org.connectbot.data.entity.Host

/**
 * Data Access Object for SSH/Telnet host configurations.
 */
@Dao
interface HostDao {
    @Query("SELECT * FROM hosts ORDER BY nickname ASC")
    fun observeAll(): Flow<List<Host>>

    @Query("SELECT * FROM hosts ORDER BY color, nickname ASC")
    fun observeAllSortedByColor(): Flow<List<Host>>

    @Query("SELECT * FROM hosts WHERE id = :hostId")
    fun observeById(hostId: Long): Flow<Host?>

    @Query("SELECT * FROM hosts WHERE id = :hostId")
    suspend fun getById(hostId: Long): Host?

    @Query("SELECT * FROM hosts ORDER BY nickname ASC")
    suspend fun getAll(): List<Host>

    @Query("SELECT * FROM hosts ORDER BY color, nickname ASC")
    suspend fun getAllSortedByColor(): List<Host>

    @Insert
    suspend fun insert(host: Host): Long

    @Update
    suspend fun update(host: Host)

    @Delete
    suspend fun delete(host: Host)

    @Query("DELETE FROM hosts WHERE id = :hostId")
    suspend fun deleteById(hostId: Long)

    @Query("SELECT * FROM hosts WHERE protocol = 'ssh' ORDER BY nickname ASC")
    suspend fun getSshHosts(): List<Host>

    @Query("SELECT * FROM hosts WHERE protocol = 'ssh' ORDER BY nickname ASC")
    fun observeSshHosts(): Flow<List<Host>>
}
