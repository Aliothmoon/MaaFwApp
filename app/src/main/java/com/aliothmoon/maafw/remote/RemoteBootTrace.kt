package com.aliothmoon.maafw.remote

import com.aliothmoon.maafw.third.Ln

/** 服务进程启动阶段诊断埋点：直接写入 Ln，启动期进 launcher 日志，握手后进特权日志环 */
object RemoteBootTrace {

    fun mark(stage: String, msg: String = "") {
        val ts = System.currentTimeMillis()
        if (msg.isEmpty()) {
            Ln.i("[BOOT] $ts $stage")
        } else {
            Ln.i("[BOOT] $ts $stage $msg")
        }
    }
}
