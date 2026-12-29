package io.nekohasekai.sagernet.database

import io.nekohasekai.sagernet.GroupType
import io.nekohasekai.sagernet.bg.SubscriptionUpdater
import io.nekohasekai.sagernet.ktx.applyDefaultValues

object GroupManager {

    interface Listener {
        suspend fun groupAdd(group: ProxyGroup)
        suspend fun groupUpdated(group: ProxyGroup)

        suspend fun groupRemoved(groupId: Long)
        suspend fun groupUpdated(groupId: Long)
    }

    interface Interface {
        suspend fun confirm(message: String): Boolean
        suspend fun alert(message: String)
        suspend fun onUpdateSuccess(
            group: ProxyGroup,
            changed: Int,
            added: List<String>,
            updated: Map<String, String>,
            deleted: List<String>,
            duplicate: List<String>,
            byUser: Boolean
        )

        suspend fun onUpdateFailure(group: ProxyGroup, message: String)
    }

    private val listeners = ArrayList<Listener>()
    var userInterface: Interface? = null

    suspend fun iterator(what: suspend Listener.() -> Unit) {
        synchronized(listeners) {
            listeners.toList()
        }.forEach { listener ->
            what(listener)
        }
    }

    fun addListener(listener: Listener) {
        synchronized(listeners) {
            listeners.add(listener)
        }
    }

    fun removeListener(listener: Listener) {
        synchronized(listeners) {
            listeners.remove(listener)
        }
    }

    suspend fun clearGroup(groupId: Long) {
        DataStore.selectedProxy = 0L
        SagerDatabase.proxyDao.deleteAll(groupId)
        iterator { groupUpdated(groupId) }
    }

    internal fun computeRearrangedUpdates(entities: List<ProxyEntity>): List<ProxyEntity> {
        val changed = ArrayList<ProxyEntity>()
        for (index in entities.indices) {
            val expectedOrder = (index + 1).toLong()
            val entity = entities[index]
            if (entity.userOrder != expectedOrder) {
                entity.userOrder = expectedOrder
                changed.add(entity)
            }
        }
        return changed
    }

    internal fun rearrangeGroupsInTransaction(
        groupIds: Collection<Long>,
        runInTransaction: (() -> Unit) -> Unit,
        loadByGroup: (Long) -> List<ProxyEntity>,
        updateChanged: (List<ProxyEntity>) -> Unit,
    ) {
        val uniqueGroupIds = groupIds.distinct()
        if (uniqueGroupIds.isEmpty()) return
        runInTransaction {
            for (groupId in uniqueGroupIds) {
                val changed = computeRearrangedUpdates(loadByGroup(groupId))
                if (changed.isNotEmpty()) {
                    updateChanged(changed)
                }
            }
        }
    }

    internal fun deleteAndRearrangeInTransaction(
        profiles: List<ProxyEntity>,
        runInTransaction: (() -> Unit) -> Unit,
        deleteBatch: (List<ProxyEntity>) -> Int,
        loadByGroup: (Long) -> List<ProxyEntity>,
        updateChanged: (List<ProxyEntity>) -> Unit,
    ): Int {
        if (profiles.isEmpty()) return 0
        val affectedGroups = profiles.mapTo(LinkedHashSet()) { it.groupId }
        var deletedCount = 0
        runInTransaction {
            deletedCount = deleteBatch(profiles)
            if (deletedCount > 0) {
                for (groupId in affectedGroups) {
                    val changed = computeRearrangedUpdates(loadByGroup(groupId))
                    if (changed.isNotEmpty()) {
                        updateChanged(changed)
                    }
                }
            }
        }
        return deletedCount
    }

    fun rearrange(groupId: Long) {
        rearrangeGroupsInTransaction(
            groupIds = listOf(groupId),
            runInTransaction = { block -> SagerDatabase.instance.runInTransaction(block) },
            loadByGroup = { id -> SagerDatabase.proxyDao.getByGroup(id) },
            updateChanged = { changed -> SagerDatabase.proxyDao.updateProxy(changed) },
        )
    }

    fun updateOrderInTransaction(entities: Collection<ProxyEntity>) {
        val toUpdate = entities.toList()
        if (toUpdate.isEmpty()) return
        SagerDatabase.instance.runInTransaction {
            SagerDatabase.proxyDao.updateProxy(toUpdate)
        }
    }

    suspend fun deleteProfilesAndRearrange(
        profiles: Collection<ProxyEntity>,
        notifyRemoved: Boolean = true,
    ) {
        val batch = profiles.toList()
        if (batch.isEmpty()) return
        val deletedCount = deleteAndRearrangeInTransaction(
            profiles = batch,
            runInTransaction = { block -> SagerDatabase.instance.runInTransaction(block) },
            deleteBatch = { list -> SagerDatabase.proxyDao.deleteProxy(list) },
            loadByGroup = { groupId -> SagerDatabase.proxyDao.getByGroup(groupId) },
            updateChanged = { changed -> SagerDatabase.proxyDao.updateProxy(changed) },
        )
        if (deletedCount == 0) return

        val deletedIds = batch.mapTo(HashSet(batch.size)) { it.id }
        if (DataStore.selectedProxy in deletedIds) {
            DataStore.selectedProxy = 0L
        }
        if (notifyRemoved) {
            for (profile in batch) {
                ProfileManager.iterator { onRemoved(profile.groupId, profile.id) }
            }
        }
    }

    suspend fun postUpdate(group: ProxyGroup) {
        iterator { groupUpdated(group) }
    }

    suspend fun postUpdate(groupId: Long) {
        postUpdate(SagerDatabase.groupDao.getById(groupId) ?: return)
    }

    suspend fun postReload(groupId: Long) {
        iterator { groupUpdated(groupId) }
    }

    suspend fun createGroup(group: ProxyGroup): ProxyGroup {
        group.userOrder = SagerDatabase.groupDao.nextOrder() ?: 1
        group.id = SagerDatabase.groupDao.createGroup(group.applyDefaultValues())
        iterator { groupAdd(group) }
        if (group.type == GroupType.SUBSCRIPTION) {
            SubscriptionUpdater.reconfigureUpdater()
        }
        return group
    }

    suspend fun updateGroup(group: ProxyGroup) {
        SagerDatabase.groupDao.updateGroup(group)
        iterator { groupUpdated(group) }
        if (group.type == GroupType.SUBSCRIPTION) {
            SubscriptionUpdater.reconfigureUpdater()
        }
    }

    suspend fun deleteGroup(groupId: Long) {
        SagerDatabase.groupDao.deleteById(groupId)
        SagerDatabase.proxyDao.deleteByGroup(groupId)
        iterator { groupRemoved(groupId) }
        SubscriptionUpdater.reconfigureUpdater()
    }

    suspend fun deleteGroup(group: List<ProxyGroup>) {
        SagerDatabase.groupDao.deleteGroup(group)
        SagerDatabase.proxyDao.deleteByGroup(group.map { it.id }.toLongArray())
        for (proxyGroup in group) iterator { groupRemoved(proxyGroup.id) }
        SubscriptionUpdater.reconfigureUpdater()
    }

}
