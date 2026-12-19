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
import org.connectbot.data.entity.KnownHost

@Dao
interface KnownHostDao {
    @Query("SELECT * FROM known_hosts WHERE host_id = :hostId")
    suspend fun getByHostId(hostId: Long): List<KnownHost>

    @Query("SELECT * FROM known_hosts WHERE host_id = :hostId AND host_key_algo = :algo")
    suspend fun getByHostIdAndAlgo(hostId: Long, algo: String): List<KnownHost>

    @Query("SELECT * FROM known_hosts WHERE host_id = :hostId AND host_key_algo = :algo AND host_key = :key LIMIT 1")
    suspend fun getByHostIdAlgoAndKey(hostId: Long, algo: String, key: ByteArray): KnownHost?

    @Query("SELECT * FROM known_hosts ORDER BY hostname, port")
    suspend fun getAll(): List<KnownHost>

    @Insert
    suspend fun insert(knownHost: KnownHost): Long

    @Update
    suspend fun update(knownHost: KnownHost)

    @Delete
    suspend fun delete(knownHost: KnownHost)

    @Query("DELETE FROM known_hosts WHERE host_id = :hostId AND host_key_algo = :algo")
    suspend fun deleteByHostIdAndAlgo(hostId: Long, algo: String)

    @Query("DELETE FROM known_hosts WHERE hostname = :hostname AND port = :port")
    suspend fun deleteByHostnameAndPort(hostname: String, port: Int)

    @Query("DELETE FROM known_hosts WHERE host_id = :hostId")
    suspend fun deleteByHostId(hostId: Long)
}
