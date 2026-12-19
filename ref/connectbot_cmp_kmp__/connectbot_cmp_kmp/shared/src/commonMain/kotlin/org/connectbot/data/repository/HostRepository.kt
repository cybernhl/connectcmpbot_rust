package org.connectbot.data.repository

import kotlinx.coroutines.flow.Flow
import org.connectbot.data.entity.Host

interface HostRepository {
    fun getAllHosts(): Flow<List<Host>>
    fun getHostsSortedByName(): Flow<List<Host>>
    fun getHostsSortedByColor(): Flow<List<Host>>
    suspend fun getHostById(id: Long): Host?
    fun observeSshHosts(): Flow<List<Host>>
    suspend fun insertHost(host: Host): Long
    suspend fun updateHost(host: Host)
    suspend fun deleteHost(host: Host)
}
