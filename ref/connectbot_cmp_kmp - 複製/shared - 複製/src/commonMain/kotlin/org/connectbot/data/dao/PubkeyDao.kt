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
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow
import org.connectbot.data.entity.KeyStorageType
import org.connectbot.data.entity.Pubkey

@Dao
interface PubkeyDao {
    @Query("SELECT * FROM pubkeys ORDER BY nickname ASC")
    fun observeAll(): Flow<List<Pubkey>>

    @Query("SELECT * FROM pubkeys WHERE storage_type = :type ORDER BY nickname ASC")
    fun observeByStorageType(type: KeyStorageType): Flow<List<Pubkey>>

    @Query("SELECT * FROM pubkeys WHERE id = :pubkeyId")
    fun observeById(pubkeyId: Long): Flow<Pubkey?>

    @Query("SELECT * FROM pubkeys WHERE id = :pubkeyId")
    suspend fun getById(pubkeyId: Long): Pubkey?

    @Query("SELECT * FROM pubkeys WHERE nickname = :nickname")
    suspend fun getByNickname(nickname: String): Pubkey?

    @Query("SELECT * FROM pubkeys ORDER BY nickname ASC")
    suspend fun getAll(): List<Pubkey>

    @Query("SELECT * FROM pubkeys WHERE allow_backup = 1")
    suspend fun getBackupable(): List<Pubkey>

    @Query("SELECT * FROM pubkeys WHERE storage_type = 'EXPORTABLE'")
    suspend fun getExportable(): List<Pubkey>

    @Query("SELECT * FROM pubkeys WHERE startup = 1")
    suspend fun getStartupKeys(): List<Pubkey>

    @Insert
    suspend fun insert(pubkey: Pubkey): Long

    @Update
    suspend fun update(pubkey: Pubkey)

    @Delete
    suspend fun delete(pubkey: Pubkey)

    @Query("UPDATE pubkeys SET allow_backup = :allowBackup WHERE id = :pubkeyId")
    suspend fun updateBackupPermission(pubkeyId: Long, allowBackup: Boolean)
}
