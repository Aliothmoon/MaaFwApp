package com.aliothmoon.maafw.privileged

import com.aliothmoon.maafw.domain.RemoteBackend
import com.aliothmoon.maafw.remote.RemoteServiceImpl

/** Root 路径；[slot] 语义同 [ShizukuProcessServiceConnector]，0 号沿用历史的 `root_service` */
class RootRemoteServiceConnector(private val slot: Int = PRIMARY_SLOT) :
    ProcessServiceConnectorBackend(SuSpawner) {

    override val backend = RemoteBackend.ROOT
    override val eventPrefix = "ROOT"
    override val processNameSuffix: String = processSuffixFor(slot, "root_service")
    override val serviceClass: Class<*> = RemoteServiceImpl::class.java
    override val logFileName: String = logNameFor(slot, "root_launch_debug")
}
