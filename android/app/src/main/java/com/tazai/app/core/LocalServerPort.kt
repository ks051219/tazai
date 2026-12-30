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

/**
 * 本地服务鉴权 token（0.1.17）：32 字节 SecureRandom 转 64 位十六进制。
 * 纯函数放这里方便单测；生成后只经 JNI 交给后端、经请求头带回，
 * 不落盘、不进日志（日志脱敏也会抹掉长十六进制串）。
 */
fun generateLocalServerToken(
    random: java.security.SecureRandom = java.security.SecureRandom(),
): String {
    val bytes = ByteArray(32)
    random.nextBytes(bytes)
    return bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}
