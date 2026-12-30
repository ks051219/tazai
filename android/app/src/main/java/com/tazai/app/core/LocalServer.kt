package com.tazai.app.core

import android.content.Context
import java.io.File

/**
 * Rust 内嵌本地服务。Cargo lib 名 tazai_server，JNI 入口签名须与后端一致：
 * com.tazai.app.core.LocalServer.nativeStart(port, rootDir, token): Int
 *
 * 0.1.17 鉴权：每次进程启动生成随机 token 传给后端，Api 每个请求带
 * `X-Tazai-Token` 头；别的 App 猜到端口也调不动本地服务。
 * token 只存内存，不落盘、不进日志。
 */
object LocalServer {
    /** 实际绑定端口；ensureStarted 成功后更新，Api 每次请求时读取。 */
    @Volatile
    var port: Int = FORMAL_LOCAL_SERVER_PORT
        private set

    /** 本次进程的鉴权 token；ensureStarted 成功后更新，Api 每次请求时读取。 */
    @Volatile
    var token: String = ""
        private set

    @Volatile
    private var started = false

    init {
        System.loadLibrary("tazai_server")
    }

    @JvmStatic
    external fun nativeStart(port: Int, rootDir: String, token: String): Int

    /** 幂等启动；返回 0 成功，其余为后端错误码。端口顺延逻辑不变。 */
    @Synchronized
    fun ensureStarted(context: Context): Int {
        if (started) return 0
        val root = File(context.filesDir, "tazai-data").apply { mkdirs() }
        val preferredPort = localServerPortForPackage(context.packageName)
        // 每次尝试启动都换新 token；只有真正启动成功的那把才对外公布，
        // 启动失败不留一把后端没认的 token 在 Api 头里。
        val candidateToken = generateLocalServerToken()
        val (code, actualPort) = tryStartLocalServer(preferredPort) { candidate ->
            nativeStart(candidate, root.absolutePath, candidateToken)
        }
        if (code == 0) {
            port = actualPort
            token = candidateToken
            started = true
        }
        return code
    }
}
