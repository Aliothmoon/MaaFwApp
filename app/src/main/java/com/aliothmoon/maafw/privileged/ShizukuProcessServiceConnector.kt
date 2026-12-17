package com.aliothmoon.maafw.privileged

import com.aliothmoon.maafw.domain.RemoteBackend
import com.aliothmoon.maafw.remote.RemoteServiceImpl

/**
 * Shizuku 唯一路径：newProcess 拉起自研 starter，见 [ShizukuSpawner]
 *
 * 每个虚拟屏一个实例：进程名按 [slot] 区分（0 号沿用历史的 `shizuku_service`），
 * 于是各路拉起的是**独立进程**，虚拟屏、采集线程、MaaFramework 句柄互不可见。
 * 日志文件也要分开，否则两路同时启动会互相 O_TRUNC 覆盖。
 */
class ShizukuProcessServiceConnector(private val slot: Int = PRIMARY_SLOT) :
    ProcessServiceConnectorBackend(ShizukuSpawner) {

    override val backend = RemoteBackend.SHIZUKU
    override val eventPrefix = "SHIZUKU"
    override val processNameSuffix: String = processSuffixFor(slot, "shizuku_service")
    override val serviceClass: Class<*> = RemoteServiceImpl::class.java
    override val logFileName: String = logNameFor(slot, "shizuku_launch_debug")

    // 进程侧失败由 alive 轮询秒级暴露，超时只兜"进程活着但不回投"；实测全链 <1s，留 10 倍余量
    override val spawnTimeoutMs: Long = 10_000L
}

/** 0 号保持原名（升级前的残留照清），其余按虚拟屏序号后缀 */
internal fun processSuffixFor(slot: Int, base: String): String =
    if (slot == PRIMARY_SLOT) base else "${base}_$slot"

/** 同上：0 号保持历史日志名，其余分开写 */
internal fun logNameFor(slot: Int, base: String): String =
    if (slot == PRIMARY_SLOT) "$base.log" else "${base}_slot$slot.log"
