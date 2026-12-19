package org.connectbot.data.repository

import kotlinx.coroutines.flow.Flow
import org.connectbot.data.entity.Profile

interface ProfileRepository {
    fun observeAll(): Flow<List<Profile>>
    fun observeById(profileId: Long): Flow<Profile?>
    suspend fun getAll(): List<Profile>
    suspend fun getById(profileId: Long): Profile?
    suspend fun getDefault(): Profile
    suspend fun create(name: String, basedOnProfileId: Long? = null): Long
    suspend fun update(profile: Profile)
    suspend fun save(profile: Profile): Long
    suspend fun delete(profileId: Long): Boolean
    suspend fun nameExists(name: String, excludeProfileId: Long? = null): Boolean
    suspend fun getHostsUsingProfile(profileId: Long): Int
    suspend fun duplicate(sourceProfileId: Long, newName: String): Long
}
