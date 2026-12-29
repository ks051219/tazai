package com.tazai.app.core

import android.content.Context
import java.io.File

/**
 * Rust 内嵌本地服务。Cargo lib 名 tazai_server，JNI 入口签名须与后端一致：
 * com.tazai.app.core.LocalServer.nativeStart(port, rootDir): Int
 */
object LocalServer {
    /** 实际绑定端口；ensureStarted 成功后更新，Api 每次请求时读取。 */
    @Volatile
    var port: Int = FORMAL_LOCAL_SERVER_PORT
        private set

    @Volatile
    private var started = false

    init {
        System.loadLibrary("tazai_server")
    }

    @JvmStatic
    external fun nativeStart(port: Int, rootDir: String): Int

    /** 幂等启动；返回 0 成功，其余为后端错误码。 */
    @Synchronized
    fun ensureStarted(context: Context): Int {
        if (started) return 0
        val root = File(context.filesDir, "tazai-data").apply { mkdirs() }
        val preferredPort = localServerPortForPackage(context.packageName)
        val (code, actualPort) = tryStartLocalServer(preferredPort) { candidate ->
            nativeStart(candidate, root.absolutePath)
        }
        if (code == 0) {
            port = actualPort
            started = true
        }
        return code
    }
}
