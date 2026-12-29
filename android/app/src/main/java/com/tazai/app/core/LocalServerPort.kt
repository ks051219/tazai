package com.tazai.app.core

/** 正式包本地服务首选端口。 */
const val FORMAL_LOCAL_SERVER_PORT = 18765

/** 测试包与正式包并排安装时使用，避免两边抢同一端口。 */
const val TEST_LOCAL_SERVER_PORT = 18766

/** 按包名选择首选端口：测试包（.test 后缀）与正式包分开。 */
fun localServerPortForPackage(packageName: String): Int =
    if (packageName.endsWith(".test")) TEST_LOCAL_SERVER_PORT else FORMAL_LOCAL_SERVER_PORT

/** 首选端口被占时依次尝试相邻端口，最多尝试 [attempts] 个。 */
fun localServerPortCandidates(preferredPort: Int, attempts: Int = 10): List<Int> =
    (0 until attempts.coerceAtLeast(1))
        .map { preferredPort + it }
        .filter { it in 1..65535 }
        .distinct()

/**
 * 启动本地服务并在启动失败（-3，含端口绑定失败）时换相邻端口重试。
 * 返回「错误码 to 实际端口」；成功时错误码为 0。非 -3 错误不重试。
 */
fun tryStartLocalServer(preferredPort: Int, starter: (Int) -> Int): Pair<Int, Int> {
    var lastCode = -3
    for (candidate in localServerPortCandidates(preferredPort)) {
        val code = starter(candidate)
        if (code == 0) return 0 to candidate
        lastCode = code
        if (code != -3) return code to preferredPort
    }
    return lastCode to preferredPort
}
