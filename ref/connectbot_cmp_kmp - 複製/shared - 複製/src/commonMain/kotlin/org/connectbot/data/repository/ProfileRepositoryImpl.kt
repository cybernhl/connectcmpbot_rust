package org.connectbot.data.repository

import kotlinx.coroutines.flow.Flow
import org.connectbot.data.ConnectBotDatabase
import org.connectbot.data.entity.Profile

class ProfileRepositoryImpl(
    private val database: ConnectBotDatabase
) : ProfileRepository {
    private val profileDao = database.profileDao()

    override fun observeAll(): Flow<List<Profile>> = profileDao.observeAll()
    override fun observeById(profileId: Long): Flow<Profile?> = profileDao.observeById(profileId)
    override suspend fun getAll(): List<Profile> = profileDao.getAll()
    override suspend fun getById(profileId: Long): Profile? = profileDao.getById(profileId)
    override suspend fun getDefault(): Profile = profileDao.getDefault() ?: Profile.createDefault()

    override suspend fun create(name: String, basedOnProfileId: Long?): Long {
        val baseProfile = if (basedOnProfileId != null) {
            profileDao.getById(basedOnProfileId) ?: Profile.createDefault()
        } else {
            Profile.createDefault()
        }
        val newProfile = baseProfile.copy(id = 0, name = name)
        return profileDao.insert(newProfile)
    }

    override suspend fun update(profile: Profile) = profileDao.update(profile)

    override suspend fun save(profile: Profile): Long = if (profile.id == 0L) {
        profileDao.insert(profile)
    } else {
        profileDao.update(profile)
        profile.id
    }

    override suspend fun delete(profileId: Long): Boolean = profileDao.deleteById(profileId) > 0
    override suspend fun nameExists(name: String, excludeProfileId: Long?): Boolean = 
        profileDao.nameExists(name, excludeProfileId)
    override suspend fun getHostsUsingProfile(profileId: Long): Int = profileDao.getHostsUsingProfile(profileId)

    override suspend fun duplicate(sourceProfileId: Long, newName: String): Long {
        val source = profileDao.getById(sourceProfileId) ?: Profile.createDefault()
        val newProfile = source.copy(id = 0, name = newName)
        return profileDao.insert(newProfile)
    }
}
