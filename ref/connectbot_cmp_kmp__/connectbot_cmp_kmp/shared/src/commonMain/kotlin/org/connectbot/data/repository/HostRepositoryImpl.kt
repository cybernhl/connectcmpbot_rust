package org.connectbot.data.repository

import kotlinx.coroutines.flow.Flow
import org.connectbot.data.ConnectBotDatabase
import org.connectbot.data.entity.Host

class HostRepositoryImpl(
    private val database: ConnectBotDatabase
) : HostRepository {
    private val hostDao = database.hostDao()

    override fun getAllHosts(): Flow<List<Host>> = hostDao.observeAll()
    override fun getHostsSortedByName(): Flow<List<Host>> = hostDao.observeAll()
    override fun getHostsSortedByColor(): Flow<List<Host>> = hostDao.observeAllSortedByColor()
    override suspend fun getHostById(id: Long): Host? = hostDao.getById(id)
    override fun observeSshHosts(): Flow<List<Host>> = hostDao.observeSshHosts()
    override suspend fun insertHost(host: Host): Long = hostDao.insert(host)
    override suspend fun updateHost(host: Host) = hostDao.update(host)
    override suspend fun deleteHost(host: Host) = hostDao.delete(host)
}
