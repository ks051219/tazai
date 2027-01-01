package com.tazai.app.data

import com.tazai.app.core.LocalServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

class ApiException(val code: String, message: String) : Exception(message)

/**
 * 备份导入结果：带回的角色数 + 导入时跳过的无效数据条数。
 * skippedCount 来自后端导入响应的 skipped；旧后端没这个字段时为 0，
 * 界面只在 >0 时明示，不把「没计数」误报成「不完整」。
 */
data class BackupImportResult(
    val importedCharacters: Int,
    val skippedCount: Int,
)

/**
 * 容错读后端跳过计数：导出响应 export_skipped、导入响应 skipped
 * （兼容旧预留名 skipped_count）；缺失、类型不对、负数都按 0。
 */
fun backupSkippedCount(obj: JSONObject): Int = maxOf(
    obj.optInt("export_skipped", 0),
    obj.optInt("skipped", 0),
    obj.optInt("skipped_count", 0),
).coerceAtLeast(0)

/** 后端 export_complete=false 表示导出不完整；字段缺失（旧后端）按完整处理，不误报。 */
fun backupMarkedIncomplete(obj: JSONObject): Boolean =
    (obj.has("export_complete") && !obj.optBoolean("export_complete", true)) ||
        (obj.has("complete") && !obj.optBoolean("complete", true))

fun parseBackupImportResult(obj: JSONObject): BackupImportResult = BackupImportResult(
    importedCharacters = obj.optInt("imported_characters"),
    skippedCount = backupSkippedCount(obj),
)

/**
 * 模型就绪判定（0.1.17）：主用或备用里有一套填了密钥才算能聊。
 * 只看「任意一套有密钥」会误判——引导测连接失败留下的非主用配置
 * 有密钥却没人用它，聊天照样发不出去，补配提醒还被误判压掉。
 */
fun modelProfilesReady(profiles: List<ModelProfile>): Boolean =
    profiles.any { (it.isPrimary || it.isFallback) && it.apiKeySet }

/**
 * 把失败翻成一句中文人话。模型/网络失败时给可重试的提示，
 * 后端已给中文 message 时原样用；空消息落回 fallback。
 */
fun friendlyError(e: Throwable, fallback: String): String {
    if (e is ApiException) {
        when (e.code) {
            "no_api_key" -> return "还没填模型密钥，先去「我」里填一下。"
            "timeout", "model_timeout" -> return "等太久了，模型没回上。你的话还留着，再试一次。"
            "network" -> return "连不上本地服务。你的话还留着，稍后再试一次。"
            "theater_level_locked" -> return chineseErrorText(
                e.message, "这一个场景的分寸当前不可用。",
            )
            "serial_locked" -> return chineseErrorText(
                e.message, "先把前面的章节演完，这一章才会解锁。",
            )
            // 模型失败原因已在后端分好类并给中文说明，原样展示。
            "model_rate_limited", "model_service_error", "model_network",
            "model_auth", "model_bad_request", "model_empty", "model_error",
            "model_insufficient_balance" ->
                return chineseErrorText(e.message, fallback)
        }
    }
    if (e is ApiException && (e.code == "db_error" || e.code.startsWith("http_"))) {
        val detail = e.message?.trim().orEmpty().take(160)
        return if (detail.isBlank()) fallback else "$fallback 详情：${e.code} $detail"
    }
    // The coroutine scope left the composition 等英文异常统一翻成中文。
    val base = chineseErrorText(e.message, fallback)
    val detail = e.message?.trim().orEmpty()
    return if (base == fallback && detail.isNotBlank() && detail != fallback) {
        "$fallback 详情：${e.javaClass.simpleName} ${detail.take(160)}"
    } else base
}

/**
 * 日志脱敏：写日志前、显示/导出日志前都过一遍。
 * 后端报错详情里可能夹带密钥、令牌、密码或带参数的地址，
 * 这些绝不能进运行日志，更不能随导出的 tazai-log.txt 流出去。
 * 只抹凭据形状的值，事件、计数、角色 id 等排查信息原样保留。
 */
fun sanitizeLogText(text: String): String {
    var out = text
    // Authorization: Bearer xxx / 裸 Bearer xxx
    out = out.replace(
        Regex("""(?i)\bBearer\s+[A-Za-z0-9._\-+/=]+"""),
        "Bearer ***",
    )
    // "api_key":"xxx"、api_key=xxx、token: xxx、password=xxx 等键值对
    // （含 URL 查询参数 ?token=xxx，值到 & 或空白为止）。
    out = out.replace(
        Regex(
            """(?i)("?(?:api[_-]?key|access[_-]?token|refresh[_-]?token|token|""" +
                """password|passwd|secret|authorization|cookie|pin)"?\s*(?::|=)\s*)""" +
                """("[^"]*"|'[^']*'|[^\s,;&}\]]+)"""
        ),
    ) { m -> m.groupValues[1] + "***" }
    // 常见密钥形状：sk-…、GitHub token、AWS access key、JWT。
    out = out.replace(Regex("""\bsk-[A-Za-z0-9_\-]{8,}"""), "sk-***")
    out = out.replace(
        Regex("""\b(?:ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9]{8,}"""), "***",
    )
    out = out.replace(Regex("""\bgithub_pat_[A-Za-z0-9_]{8,}"""), "***")
    out = out.replace(Regex("""\bAKIA[A-Z0-9]{12,}"""), "***")
    out = out.replace(
        Regex("""\beyJ[A-Za-z0-9_\-]{8,}\.[A-Za-z0-9_\-]{4,}\.[A-Za-z0-9_\-]{4,}"""),
        "***",
    )
    // 长十六进制串多半是摘要/密钥（时间戳、id 不会这么长），一并抹掉。
    out = out.replace(Regex("""\b[0-9a-fA-F]{32,}\b"""), "***")
    return out
}

/**
 * 开场白全量写请求组装（0.1.4）：统一列表第一条作 theater_opening、
 * 其余作 alternate_greetings 字符串数组，一次 PUT 全量覆盖。
 * 删光时两边都空（主开场空串 + 空数组），后端据此清掉全部开场。
 */
fun openingUpdateFields(openings: List<String>): JSONObject {
    val split = splitOpenings(openings)
    return JSONObject()
        .put("theater_opening", split.theaterOpening)
        .put("alternate_greetings", JSONArray(split.alternateGreetings))
}

/**
 * 本地 Rust 服务客户端；端口由 LocalServer 按包名选择并在占用时自动顺延。
 * 0.1.17：每个请求带 X-Tazai-Token 鉴权头；全部 suspend 接口的函数体
 * 都在 Dispatchers.IO 上跑（请求 + JSON 解析一起），调用方在主线程
 * launch 也不会把 settings/plugins 这类重型解析压到主线程。
 * 新增接口请沿用 `= withContext(Dispatchers.IO) { ... }` 形状。
 */
object Api {
    /**
     * 读超时与后端对齐（0.1.9）：后端单次模型调用 90 秒，自动重试一次
     * + 备用配置重试 + 选项补生成叠加，前端等 420 秒才不会先放弃；
     * 放弃了后端还在跑，重发又撞幂等键。后台类（主动/日记）300 秒。
     */
    const val MODEL_TIMEOUT_MS = 420_000
    const val BACKGROUND_TIMEOUT_MS = 300_000

    private val base: String get() = "http://127.0.0.1:${LocalServer.port}"

    /** 本地时间+时区偏移，后端靠它感知时段与日记日期归属
     *  （"yyyy-MM-dd HH:mm +08:00"，偏移随手机时区，不写死）。 */
    private fun localTimeNow(): String {
        val now = Date()
        val offsetMin = TimeZone.getDefault().getOffset(now.time) / 60000
        val sign = if (offsetMin < 0) "-" else "+"
        val a = kotlin.math.abs(offsetMin)
        return SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.CHINA).format(now) +
            " %s%02d:%02d".format(sign, a / 60, a % 60)
    }

    private fun tzOffsetMinutes(): Int =
        TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 60000

    private suspend fun request(
        method: String,
        path: String,
        body: JSONObject? = null,
        timeoutMs: Int = 15_000,
    ): String = withContext(Dispatchers.IO) {
        val conn = (URL(base + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 5_000
            readTimeout = timeoutMs
            setRequestProperty("Accept", "application/json")
            // 本地服务鉴权（0.1.17）：每个请求都带本次进程的 token。
            LocalServer.token.takeIf { it.isNotEmpty() }
                ?.let { setRequestProperty("X-Tazai-Token", it) }
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }
        try {
            if (body != null) {
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
            val status = conn.responseCode
            val text = (if (status in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader(Charsets.UTF_8)?.readText().orEmpty()
            if (status !in 200..299) {
                val err = runCatching { JSONObject(text).optJSONObject("error") }.getOrNull()
                throw ApiException(
                    err?.optString("code").orEmpty().ifBlank { "http_$status" },
                    err?.optString("message").orEmpty().ifBlank { "请求失败（$status）" },
                )
            }
            text
        } catch (e: ApiException) {
            throw e
        } catch (e: CancellationException) {
            // 协程取消不是失败，绝不能吞掉改成网络错误。
            throw e
        } catch (e: SocketTimeoutException) {
            throw ApiException("timeout", "等太久了，模型没回上。再试一次。")
        } catch (e: ConnectException) {
            throw ApiException("network", "连不上本地服务，请稍后再试。")
        } catch (e: Exception) {
            throw ApiException("network", "连不上本地服务，请稍后再试。")
        } finally {
            conn.disconnect()
        }
    }

    /**
     * 流式请求（0.1.12）：后端 NDJSON 事件流，delta 行是累计展示
     * 文本（整段替换上屏），final 行 data 与整段接口同形，error 行
     * 抛 ApiException。设置里关流式时后端整段跑、只回 final。
     */
    private suspend fun streamRequest(
        path: String,
        body: JSONObject,
        onDelta: (String) -> Unit,
    ): JSONObject = withContext(Dispatchers.IO) {
        val conn = (URL(base + path).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 5_000
            readTimeout = MODEL_TIMEOUT_MS
            doOutput = true
            setRequestProperty("Accept", "application/x-ndjson")
            LocalServer.token.takeIf { it.isNotEmpty() }
                ?.let { setRequestProperty("X-Tazai-Token", it) }
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
        }
        try {
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val status = conn.responseCode
            if (status !in 200..299) {
                val text = conn.errorStream?.bufferedReader(Charsets.UTF_8)
                    ?.readText().orEmpty()
                val err = runCatching { JSONObject(text).optJSONObject("error") }.getOrNull()
                throw ApiException(
                    err?.optString("code").orEmpty().ifBlank { "http_$status" },
                    err?.optString("message").orEmpty().ifBlank { "请求失败（$status）" },
                )
            }
            var finalData: JSONObject? = null
            conn.inputStream.bufferedReader(Charsets.UTF_8).forEachLine { line ->
                val trimmed = line.trim()
                if (trimmed.isEmpty()) return@forEachLine
                val obj = runCatching { JSONObject(trimmed) }.getOrNull()
                    ?: return@forEachLine
                when (obj.optString("type")) {
                    "delta" -> onDelta(obj.optString("text"))
                    "final" -> finalData = obj.optJSONObject("data") ?: JSONObject()
                    "error" -> {
                        val err = obj.optJSONObject("error")
                        throw ApiException(
                            err?.optString("code").orEmpty().ifBlank { "model_error" },
                            err?.optString("message").orEmpty()
                                .ifBlank { "回复失败，再试一次。" },
                        )
                    }
                }
            }
            finalData ?: throw ApiException("network", "回复中途断开了，再试一次。")
        } catch (e: ApiException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: SocketTimeoutException) {
            throw ApiException("timeout", "等太久了，模型没回上。再试一次。")
        } catch (e: Exception) {
            throw ApiException("network", "连不上本地服务，请稍后再试。")
        } finally {
            conn.disconnect()
        }
    }

    suspend fun waitHealthy(retries: Int = 40): Boolean = withContext(Dispatchers.IO) {
        repeat(retries) {
            val ok = runCatching {
                JSONObject(request("GET", "/health", timeoutMs = 2_000)).optBoolean("ok")
            }.getOrDefault(false)
            if (ok) return@withContext true
            delay(250)
        }
        return@withContext false
    }

    /**
     * 上次已记过的「过滤异常项」签名。切 tab/回前台都会刷新列表，
     * 同一批异常项不反复刷日志；异常构成一变（或恢复正常后再出现）
     * 就重新记，绝不静默吞掉。
     */
    @Volatile
    private var lastCharacterFilterSignature: String? = null

    suspend fun characters(): List<CharacterItem> = withContext(Dispatchers.IO) {
        val text = request("GET", "/characters?tz_offset_minutes=${tzOffsetMinutes()}")
        val arr = runCatching { JSONArray(text) }.getOrElse {
            JSONObject(text).optJSONArray("characters") ?: JSONArray()
        }
        // 逐项容错：一项坏不拖死全表；id<=0/重复过滤防列表 key 崩溃。
        // 被过滤的每一类都计数记日志（只记 id 和数量，不记名字等内容），
        // 免得角色「凭空消失」时无从排查。
        val seen = mutableSetOf<Long>()
        val result = mutableListOf<CharacterItem>()
        val invalidIds = mutableListOf<Long>()
        val duplicateIds = mutableListOf<Long>()
        var unparsable = 0
        var firstParseError: String? = null
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i)
            val item = obj?.let {
                runCatching { parseCharacterItem(it) }
                    .onFailure { e ->
                        if (firstParseError == null) {
                            firstParseError =
                                e.javaClass.simpleName + ": " + (e.message ?: "").take(120)
                        }
                    }
                    .getOrNull()
            }
            when {
                item == null -> unparsable++
                item.id <= 0 -> invalidIds.add(item.id)
                !seen.add(item.id) -> duplicateIds.add(item.id)
                else -> result.add(item)
            }
        }
        if (invalidIds.isEmpty() && duplicateIds.isEmpty() && unparsable == 0) {
            lastCharacterFilterSignature = null
        } else {
            val signature =
                "invalid=$invalidIds duplicate=$duplicateIds unparsable=$unparsable"
            if (signature != lastCharacterFilterSignature) {
                lastCharacterFilterSignature = signature
                logEventAsync(
                    "characters_filtered",
                    "角色列表过滤了异常项：" +
                        "id≤0 共 ${invalidIds.size} 项（ids=${invalidIds.take(10)}），" +
                        "重复 id 共 ${duplicateIds.size} 项（ids=${duplicateIds.take(10)}），" +
                        "解析失败共 $unparsable 项" +
                        (firstParseError?.let { "（首个错误：$it）" } ?: "") +
                        "；实际返回 ${result.size} 位。",
                )
            }
        }
        return@withContext result
    }

    suspend fun character(id: Long): CharacterDetail = withContext(Dispatchers.IO) { parseCharacterDetail(JSONObject(request("GET", "/characters/$id?tz_offset_minutes=${tzOffsetMinutes()}"))) }

    suspend fun createCharacter(
        name: String, age: Int?, summary: String, description: String, relationship: String,
        // 0.1.18：性别必须由用户确认（女/男/其他），不再默认女。
        gender: String,
        metDate: String = "",
        // 0.1.15 模式预设：mode + mode_switches 随创建发送。
        mode: String = "long",
        modeSwitches: ModeSwitches = defaultModeSwitches(mode),
        // 记性性格档位：五档 key，默认均衡。
        memoryTier: String = "balanced",
    ): CharacterDetail = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("name", name)
            .put("met_date", metDate)
            .put("summary", summary)
            .put("description", description)
            .put("relationship", relationship)
            .put("gender", gender)
            .put("mode", normalizeCharacterMode(mode))
            .put("mode_switches", modeSwitches.toJson())
            .put("memory_tier", normalizeMemoryTier(memoryTier))
        if (age != null) body.put("age", age)
        return@withContext parseCharacterDetail(JSONObject(request("POST", "/characters", body)))
    }

    /** 导入确认页预览（0.1.0）：只解析不落库，取消不写数据。 */
    suspend fun importPreview(card: JSONObject): ImportPreview = withContext(Dispatchers.IO) { parseImportPreview(
            JSONObject(request("POST", "/characters/import/preview",
                JSONObject().put("card", card)))
        ) }

    suspend fun importCharacter(
        card: JSONObject, age: Int?, relationship: String, gender: String,
        useCardSystemPrompt: Boolean = false, phiPlacement: String = "theater_prompt",
        metDate: String = "",
        mode: String = "long",
        modeSwitches: ModeSwitches = defaultModeSwitches(mode),
    ): CharacterDetail = withContext(Dispatchers.IO) {
        val body = JSONObject().put("card", card).put("relationship", relationship)
            .put("met_date", metDate)
            .put("gender", gender)
            .put("use_card_system_prompt", useCardSystemPrompt)
            .put("phi_placement", phiPlacement)
            .put("mode", normalizeCharacterMode(mode))
            .put("mode_switches", modeSwitches.toJson())
        if (age != null) body.put("age", age)
        return@withContext parseCharacterDetail(JSONObject(request("POST", "/characters/import", body)))
    }

    /**
     * 更新角色资料：fields 原样透传给后端（PUT /characters/{id}）。
     * 0.1.4 起资料页会带 address_term（非空=手动称呼，空串=清空恢复自动）、
     * theater_opening + alternate_greetings（开场白全量写，见 openingUpdateFields）。
     */
    suspend fun updateCharacter(id: Long, fields: JSONObject): CharacterDetail = withContext(Dispatchers.IO) { parseCharacterDetail(JSONObject(request("PUT", "/characters/$id", fields))) }

    suspend fun deleteCharacter(id: Long): Unit = withContext(Dispatchers.IO) {
        request("DELETE", "/characters/$id")
    }

    /**
     * 取一窗消息（最新在后）。beforeId 为分页游标：只取更早的消息。
     * 解析在 IO 线程做，不占主线程（0.0.19 流畅度）。
     */
    suspend fun messages(
        id: Long,
        kind: String = "daily",
        limit: Int = 60,
        beforeId: Long? = null,
    ): List<ChatMessage> = withContext(Dispatchers.IO) {
        val cursor = if (beforeId != null && beforeId > 0) "&before_id=$beforeId" else ""
        val arr = JSONArray(
            request("GET", "/characters/$id/messages?kind=$kind&limit=$limit$cursor")
        )
        // optJSONObject+mapNotNull：单个非对象元素只跳过它自己，不拖死整表。
        (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let(::parseMessage) }
    }

    /** 聊天可能等模型，放宽超时。带本地时间，后端据此感知时段。 */
    suspend fun chat(
        id: Long, text: String, quoteMessageId: Long? = null, clientMsgId: String = "",
        onDelta: (String) -> Unit = {},
    ): ChatSendResult = withContext(Dispatchers.IO) {
        val body = JSONObject().put("text", text).put("local_time", localTimeNow())
        if (quoteMessageId != null && quoteMessageId > 0) {
            body.put("quote_message_id", quoteMessageId)
        }
        if (clientMsgId.isNotBlank()) body.put("client_msg_id", clientMsgId)
        val o = streamRequest("/characters/$id/chat/stream", body, onDelta)
        return@withContext ChatSendResult(
            reply = o.optString("reply"),
            userMessageId = o.optLong("user_message_id"),
            replyMessageId = o.optLong("reply_message_id"),
            streamTruncated = o.optFlexibleBoolean("stream_truncated", false),
        )
    }

    /** 让她记住这句（钉重要记忆不淡忘）。 */
    suspend fun rememberMessage(id: Long, messageId: Long): Unit = withContext(Dispatchers.IO) {
        request("POST", "/characters/$id/messages/$messageId/remember", JSONObject())
    }

    /** 删除一条日常消息。 */
    suspend fun deleteMessage(id: Long, messageId: Long): Unit = withContext(Dispatchers.IO) {
        request("DELETE", "/characters/$id/messages/$messageId")
    }

    /** 重新生成她的一条回复，返回新内容。 */
    suspend fun regenerateMessage(id: Long, messageId: Long): String = withContext(Dispatchers.IO) {
        val body = JSONObject().put("local_time", localTimeNow())
        return@withContext JSONObject(
            request(
                "POST", "/characters/$id/messages/$messageId/regenerate",
                body, timeoutMs = MODEL_TIMEOUT_MS,
            )
        ).optString("reply")
    }

    /** 手账已读：点进手账后清更新提示/红点。失败静默由调用方处理。 */
    /** 清理日常聊天（0.1.13）：days>0 只清 N 天以前，返回删除条数。 */
    suspend fun clearMessages(id: Long, olderThanDays: Int): Int = withContext(Dispatchers.IO) { JSONObject(request("POST", "/characters/$id/messages/clear",
            JSONObject().put("older_than_days", olderThanDays)))
            .optInt("deleted", 0) }

    suspend fun resetCharacter(id: Long): Unit = withContext(Dispatchers.IO) {
        request("POST", "/characters/$id/reset", JSONObject())
        invalidateTheaterCache()
    }

    suspend fun dataUsage(): List<DataUsageItem> = withContext(Dispatchers.IO) {
        val arr = JSONObject(request("GET", "/data/usage")).optJSONArray("items")
            ?: JSONArray()
        return@withContext (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            DataUsageItem(o.optLong("character_id"), o.optSafeText("name"),
                o.optLong("message_count"), o.optLong("bytes"))
        }
    }

    suspend fun hearts(id: Long): List<HeartItem> = withContext(Dispatchers.IO) {
        val arr = JSONObject(request("GET", "/characters/$id/hearts"))
            .optJSONArray("items") ?: JSONArray()
        return@withContext (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            HeartItem(o.optLong("id"), o.optSafeText("kind"), o.optSafeText("content"),
                o.optSafeText("source"), o.optSafeText("status").ifBlank { "open" },
                o.optSafeText("created_at"))
        }
    }

    suspend fun resolveHeart(heartId: Long, action: String): Unit = withContext(Dispatchers.IO) {
        request("POST", "/hearts/$heartId/resolve", JSONObject().put("action", action))
    }

    /** 一周生活线 + 纪念物 + 共同小事（0.1.16），容错解析。 */
    suspend fun lifeLine(id: Long): LifeLineInfo = withContext(Dispatchers.IO) {
        val root = JSONObject(request("GET", "/characters/$id/life-line"))
        val w = root.optJSONObject("weekly")
        val weekly = w?.let {
            WeeklyLineInfo(
                it.optSafeText("title"), it.optSafeText("detail"),
                it.optSafeText("status").ifBlank { "active" },
                it.optInt("day_index", 0), it.optSafeText("today_beat"),
            )
        }
        val keepsakes = root.optJSONArray("keepsakes")?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.let { o ->
                    KeepsakeItem(o.optLong("id"), o.optSafeText("title"),
                        o.optSafeText("quote"), o.optSafeText("kept_date"))
                }
            }
        } ?: emptyList()
        val moments = root.optJSONArray("shared_moments")?.let { arr ->
            (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.let { o ->
                    SharedMomentItem(o.optLong("id"), o.optSafeText("kind"),
                        o.optSafeText("title"),
                        o.optSafeText("status").ifBlank { "invited" })
                }
            }
        } ?: emptyList()
        return@withContext LifeLineInfo(weekly, keepsakes, moments)
    }

    suspend fun respondSharedMoment(momentId: Long, action: String): Unit = withContext(Dispatchers.IO) {
        request("POST", "/shared-moments/$momentId/respond",
            JSONObject().put("action", action))
    }

    suspend fun journalSeen(id: Long): Unit = withContext(Dispatchers.IO) {
        request("POST", "/characters/$id/journal/seen", JSONObject())
    }

    /** 打开聊天后把未读游标推到最新日常消息，列表红点消失。 */
    suspend fun markChatSeen(id: Long): Unit = withContext(Dispatchers.IO) {
        request("POST", "/characters/$id/chat/seen", JSONObject())
    }

    /**
     * 日记自动写检查（0.0.20）：后台静默调用，每天每角色最多一篇、
     * 失败当天不重试（后端保证）。返回新写篇数。
     */
    suspend fun diariesAutoCheck(): Int = withContext(Dispatchers.IO) {
        val body = JSONObject().put("local_time", localTimeNow())
        return@withContext JSONObject(request("POST", "/diaries/auto-check", body, timeoutMs = BACKGROUND_TIMEOUT_MS))
            .optInt("created", 0)
    }

    // ---- 小剧场 ----

    /** 场景单 + 已删预设场景数量（恢复入口据此显示）。兼容旧版纯数组形状。 */
    /**
     * 场景单逐项容错（0.0.21）：一项坏/重复 id 只跳过那一项，
     * 不拖死整张场景单，更不让进剧场闪退。
     */
    private fun parseTheaterScenes(arr: JSONArray): List<TheaterScene> {
        val seen = mutableSetOf<String>()
        val out = mutableListOf<TheaterScene>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val scene = runCatching { parseTheaterScene(obj) }.getOrNull() ?: continue
            if (scene.id.isBlank() || !seen.add(scene.id)) continue
            out.add(scene)
        }
        return out
    }

    // 0.1.0 进剧场延迟修复：场景单缓存。进聊天/手账时后台预加载，
    // 点进小剧场先用缓存秒开、再后台刷新；缓存只存最近一位角色。
    @Volatile private var theaterCacheId: Long = -1L
    @Volatile private var theaterCache: TheaterSceneList? = null

    fun cachedTheaterScenes(id: Long): TheaterSceneList? =
        if (theaterCacheId == id) theaterCache else null

    /** 插件装/卸/开关变化后场景单口径变了，清缓存防选场景页先闪旧状态。 */
    fun invalidateTheaterCache() {
        theaterCacheId = -1L
        theaterCache = null
    }

    /** 后台预加载场景单（失败静默，进剧场时正常加载兜底）。 */
    fun prefetchTheaterScenes(id: Long) {
        if (cachedTheaterScenes(id) != null) return
        logScope.launch { runCatching { theaterScenes(id) } }
    }

    suspend fun theaterScenes(id: Long): TheaterSceneList = withContext(Dispatchers.IO) {
        val result = theaterScenesFresh(id)
        theaterCacheId = id
        theaterCache = result
        return@withContext result
    }

    private suspend fun theaterScenesFresh(id: Long): TheaterSceneList = withContext(Dispatchers.IO) {
        val text = request("GET", "/characters/$id/theater/scenes")
        val trimmed = text.trimStart()
        if (trimmed.startsWith("[")) {
            val arr = JSONArray(text)
            TheaterSceneList(
                scenes = parseTheaterScenes(arr),
                hiddenPresetCount = 0,
            )
        } else {
            val obj = JSONObject(text)
            val arr = obj.optJSONArray("scenes") ?: JSONArray()
            val personasArr = obj.optJSONArray("personas")
            val greetingsArr = obj.optJSONArray("greetings")
            val activeObj = obj.optJSONObject("active_session")
            TheaterSceneList(
                scenes = parseTheaterScenes(arr),
                hiddenPresetCount = obj.optInt("hidden_preset_count", 0),
                personas = if (personasArr == null) emptyList() else
                    (0 until personasArr.length()).mapNotNull { i ->
                        val p = personasArr.optJSONObject(i) ?: return@mapNotNull null
                        parseTheaterPersona(p)
                    }.filter { it.name.isNotBlank() },
                greetings = if (greetingsArr == null) emptyList() else
                    (0 until greetingsArr.length()).mapNotNull { i ->
                        val g = greetingsArr.optJSONObject(i) ?: return@mapNotNull null
                        parseTheaterGreeting(g, i)
                    },
                theaterLevelAvailable = obj.optFlexibleBoolean("theater_level_available", false),
                choicesEnabled = obj.optFlexibleBoolean("choices_enabled", true),
                serialProgress = parseSerialProgress(obj),
                activeSession = activeObj?.let {
                    TheaterActiveSession(
                        it.optLong("session_id"), it.optSafeText("title"),
                        it.optSafeText("level"), it.optSafeText("persona_name"),
                    )
                }?.takeIf { it.sessionId > 0 },
            )
        }
    }

    /** 保存自建/编辑场景（0.1.8）；sceneId 为空=新增，user:{id}=改自建，
     *  预设/插件 id=存用户版本并隐藏原场景。 */
    suspend fun saveUserScene(
        id: Long, sceneId: String, title: String, subtitle: String,
        prompt: String, level: String,
    ): Unit = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("scene_id", sceneId).put("title", title)
            .put("subtitle", subtitle).put("prompt", prompt).put("level", level)
        request("POST", "/characters/$id/theater/scenes/save", body)
        invalidateTheaterCache()
    }

    /** 身份管理（0.1.13）：「我」页统一列表/新增/改绑。 */
    suspend fun personas(): List<TheaterPersona> = withContext(Dispatchers.IO) {
        val arr = JSONObject(request("GET", "/theater/personas")).optJSONArray("personas")
            ?: JSONArray()
        return@withContext (0 until arr.length()).mapNotNull { i ->
            val p = arr.optJSONObject(i) ?: return@mapNotNull null
            parseTheaterPersona(p)
        }.filter { it.name.isNotBlank() }
    }

    suspend fun createPersona(
        name: String, desc: String, boundCharacterId: Long,
        gender: String = "", pronoun: String = "",
    ): Unit = withContext(Dispatchers.IO) {
        request("POST", "/theater/personas", JSONObject()
            .put("name", name.trim()).put("description", desc.trim())
            .put("gender", normalizeGender(gender)).put("pronoun", pronoun.trim())
            .put("bound_character_id", boundCharacterId))
        invalidateTheaterCache()
    }

    suspend fun updatePersona(
        id: Long, name: String, desc: String, boundCharacterId: Long,
        gender: String = "", pronoun: String = "",
    ): Unit = withContext(Dispatchers.IO) {
        request("PUT", "/theater/personas/$id", JSONObject()
            .put("name", name.trim()).put("description", desc.trim())
            .put("gender", normalizeGender(gender)).put("pronoun", pronoun.trim())
            .put("bound_character_id", boundCharacterId))
        invalidateTheaterCache()
    }

    /** 删除已保存身份。 */
    suspend fun deletePersona(personaId: Long): Unit = withContext(Dispatchers.IO) {
        request("DELETE", "/theater/personas/$personaId")
        invalidateTheaterCache()
    }

    /** 删除一个场景（预设/插件进 hidden 清单，自建场景删行）；返回已删总数。 */
    suspend fun deletePresetScene(id: Long, sceneId: String): Int = withContext(Dispatchers.IO) {
        val body = JSONObject().put("scene_id", sceneId)
        return@withContext JSONObject(request("POST", "/characters/$id/theater/presets/delete", body))
            .optInt("hidden_preset_count", 0)
    }

    /**
     * 开演。预设场景传 sceneId；自定义场景传 title/prompt/level（L0/L1/L2）。
     * 分级不满足时后端返回 403，code=theater_level_locked。
     */
    suspend fun theaterStart(
        id: Long,
        sceneId: String? = null,
        title: String? = null,
        prompt: String? = null,
        level: String? = null,
        personaId: Long? = null,
        personaName: String? = null,
        personaDesc: String? = null,
        personaTemporary: Boolean = false,
        greetingIndex: Int = 0,
        choicesEnabled: Boolean? = null,
    ): TheaterStart = withContext(Dispatchers.IO) {
        val body = JSONObject().put("local_time", localTimeNow())
        if (sceneId != null) body.put("scene_id", sceneId)
        if (!title.isNullOrBlank()) body.put("title", title)
        if (!prompt.isNullOrBlank()) body.put("prompt", prompt)
        if (!level.isNullOrBlank()) body.put("level", level)
        if (personaId != null && personaId > 0) body.put("persona_id", personaId)
        if (!personaName.isNullOrBlank()) body.put("persona_name", personaName.trim())
        if (!personaDesc.isNullOrBlank()) body.put("persona_desc", personaDesc.trim())
        if (personaTemporary) body.put("persona_temporary", true)
        if (greetingIndex > 0) body.put("greeting_index", greetingIndex)
        if (choicesEnabled != null) body.put("choices_enabled", choicesEnabled)
        return@withContext parseTheaterStart(
            JSONObject(request("POST", "/characters/$id/theater/start", body, timeoutMs = MODEL_TIMEOUT_MS))
        )
    }

    suspend fun theaterChat(
        id: Long, sessionId: Long, text: String,
        clientMsgId: String = "", choicesEnabled: Boolean? = null,
        onDelta: (String) -> Unit = {},
    ): TheaterReply = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("session_id", sessionId)
            .put("text", text)
            .put("local_time", localTimeNow())
        if (clientMsgId.isNotBlank()) body.put("client_msg_id", clientMsgId)
        if (choicesEnabled != null) body.put("choices_enabled", choicesEnabled)
        return@withContext parseTheaterReply(
            streamRequest("/characters/$id/theater/chat/stream", body, onDelta)
        )
    }

    suspend fun theaterResume(id: Long, sessionId: Long): TheaterStart = withContext(Dispatchers.IO) {
        val body = JSONObject().put("session_id", sessionId)
        return@withContext parseTheaterStart(
            JSONObject(request("POST", "/characters/$id/theater/resume", body, timeoutMs = 60_000))
        )
    }

    /** 结束演出，返回余韵文本。carry=false 就留在剧场，日常不提。 */
    suspend fun theaterEnd(id: Long, sessionId: Long, carryToDaily: Boolean = true): String = withContext(Dispatchers.IO) {
        val body = JSONObject().put("session_id", sessionId)
            .put("carry_to_daily", carryToDaily)
        return@withContext JSONObject(
            request("POST", "/characters/$id/theater/end", body, timeoutMs = 60_000)
        ).optString("afterglow")
    }

    suspend fun theaterMessages(id: Long, sessionId: Long): List<ChatMessage> = withContext(Dispatchers.IO) {
        val arr = JSONArray(
            request("GET", "/characters/$id/messages?kind=theater&session_id=$sessionId")
        )
        return@withContext (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let(::parseMessage) }
    }

    // ---- 纪念日（0.0.17）----

    suspend fun anniversaries(characterId: Long): AnniversaryInfo = withContext(Dispatchers.IO) { parseAnniversaryInfo(JSONObject(request("GET", "/characters/$characterId/anniversaries?tz_offset_minutes=${tzOffsetMinutes()}"))) }

    suspend fun createAnniversary(characterId: Long, title: String, month: Int, day: Int): Unit = withContext(Dispatchers.IO) {
        val body = JSONObject().put("title", title).put("month", month).put("day", day)
        request("POST", "/characters/$characterId/anniversaries", body)
    }

    suspend fun deleteAnniversary(anniversaryId: Long): Unit = withContext(Dispatchers.IO) {
        request("DELETE", "/anniversaries/$anniversaryId")
    }

    // ---- 关系变化（0.0.18）----

    suspend fun relationshipEvents(characterId: Long): List<RelationshipEvent> = withContext(Dispatchers.IO) { parseRelationshipEvents(
            JSONObject(request("GET", "/characters/$characterId/relationship-events"))
        ) }

    // ---- 备份 ----

    /** 导出备份 JSON 对象（密钥不进备份，后端保证）。大 JSON 解析移后台（B批）。 */
    suspend fun exportBackup(): JSONObject = withContext(Dispatchers.IO) {
        JSONObject(request("GET", "/backup/export", timeoutMs = 60_000))
    }

    /**
     * 导入备份，mode 为 "merge"（合并）或 "replace"（覆盖恢复）。
     * 返回带回的角色数和跳过的无效数据条数（后端 skipped）。
     */
    suspend fun importBackup(backup: JSONObject, mode: String): BackupImportResult = withContext(Dispatchers.IO) {
        // 单角色文件绝不进覆盖恢复（0.1.17 前端守卫，后端也验）：
        // export_scope=character 的文件只带一位，replace 会把其他 TA 全清掉。
        // 单角色导入走 importCharacterBackup（merge），不在这里拦。
        if (mode == "replace" &&
            backup.optString("export_scope").trim().equals("character", ignoreCase = true)
        ) {
            throw IllegalArgumentException(
                "这是单角色导出文件，不能覆盖恢复。请用「分角色导出 / 导入」里的" +
                    "「导入一位角色」，TA 会作为新角色加入，不会动现有的角色。"
            )
        }
        val body = JSONObject().put("backup", backup).put("mode", mode)
        // 单角色文件走单角色口径（后端按 import_scope 区分，防误覆盖）。
        if (backup.optString("export_scope").trim().equals("character", ignoreCase = true)) {
            body.put("import_scope", "character")
        }
        return@withContext parseBackupImportResult(
            JSONObject(request("POST", "/backup/import", body, timeoutMs = BACKGROUND_TIMEOUT_MS))
        )
    }

    /**
     * 分角色导出：借全量备份在本机过滤出这一位，文件里只留她的数据，
     * 不带全局设置和模型配置。聊天、记忆、世界书、日记、正则和状态字段都跟她走。
     * 返回 (文件内容, 全量导出时未能包含的条数)：计数只给界面提示，
     * 不写进文件，免得污染备份格式。
     */
    suspend fun exportCharacterBackup(characterId: Long): Pair<JSONObject, Int> =
        withContext(Dispatchers.IO) {
        val backup = exportBackup()
        val characters = backup.optJSONArray("characters")
            ?: throw IllegalArgumentException("没能导出这位角色，再试一次。")
        var selected: JSONObject? = null
        for (i in 0 until characters.length()) {
            val character = characters.optJSONObject(i) ?: continue
            if (character.optLong("id") == characterId) {
                selected = character
                break
            }
        }
        val character = selected
            ?: throw IllegalArgumentException("没找到这位角色，可能已经被删除。")
        val file = JSONObject()
            .put("app", "tazai")
            .put("backup_version", 1)
            .put("export_scope", "character")
            .put("exported_at", backup.optString("exported_at"))
            .put("character_name", character.optString("name"))
            .put("characters", JSONArray().put(character))
        file to backupSkippedCount(backup)
        }

    /** 单角色文件里那位角色的名字，导入前给用户确认；读不出返回空串。 */
    fun characterBackupName(file: JSONObject): String {
        val character = singleCharacterFromFile(file) ?: return ""
        return character.optSafeText("name").trim()
    }

    /**
     * 分角色导入：只接受一位角色的文件，作为新角色合并进来，
     * 不覆盖当前角色，也不带入文件里的全局设置/模型配置。
     * 兼容本应用单角色导出、全量备份里只有一位、以及 {character:{...}} 形状。
     * 返回 (导入的那位角色名字, 跳过的无效数据条数)。
     */
    suspend fun importCharacterBackup(file: JSONObject): Pair<String, Int> = withContext(Dispatchers.IO) {
        val character = singleCharacterFromFile(file)
            ?: throw IllegalArgumentException(
                "这不是单角色导出文件。请选择从「数据与备份」里导出的那一位角色文件。"
            )
        val name = character.optSafeText("name").trim()
        if (name.isBlank()) {
            throw IllegalArgumentException("这个文件里没有角色名字，没法导入。")
        }
        val backup = JSONObject()
            .put("app", "tazai")
            .put("backup_version", 1)
            .put("export_scope", "character")
            .put("characters", JSONArray().put(character))
        val imported = importBackup(backup, "merge")
        if (imported.importedCharacters <= 0) {
            throw IllegalArgumentException("没能导入这位角色，请确认文件完整后再试。")
        }
        return@withContext name to imported.skippedCount
    }

    private fun singleCharacterFromFile(file: JSONObject): JSONObject? {
        file.optJSONObject("character")?.let { return it }
        val characters = file.optJSONArray("characters")
        if (characters != null) {
            if (file.has("app") && file.optString("app") != "tazai") return null
            if (file.has("backup_version") && file.optInt("backup_version", -1) != 1) {
                return null
            }
            // 多位角色是全量备份，不在这里悄悄全导入。
            if (characters.length() != 1) return null
            return characters.optJSONObject(0)
        }
        // 裸角色对象：至少要有名字和设定/简介之一。
        val looksLikeCharacter = file.optSafeText("name").isNotBlank() &&
            (file.has("description") || file.has("summary") ||
                file.has("world_entries") || file.has("messages"))
        return if (looksLikeCharacter) file else null
    }

    // ---- 运行日志 ----

    /**
     * 读取运行日志全文，后端回 {"text": "..."}；纯文本响应也接受。
     * 显示和导出共用这一份，返回前统一脱敏：后端日志里万一夹了
     * 密钥形状的内容，也不能原样显示或随导出文件流出去。
     * 后端空日志回占位句「暂无日志。」，归一成空串，页面走空状态。
     */
    suspend fun logs(): String = withContext(Dispatchers.IO) {
        val text = request("GET", "/logs", timeoutMs = 30_000)
        val trimmed = text.trim()
        val raw = if (!trimmed.startsWith("{")) {
            text
        } else {
            val obj = runCatching { JSONObject(trimmed) }.getOrNull()
            when {
                obj == null -> text
                obj.has("text") -> obj.optString("text")
                obj.has("logs") -> obj.optString("logs")
                else -> text
            }
        }
        if (raw.trim() == "暂无日志。") return@withContext ""
        return@withContext sanitizeLogText(raw)
    }

    /** 清空运行日志。 */
    suspend fun clearLogs(): Unit = withContext(Dispatchers.IO) {
        request("DELETE", "/logs")
    }

    /**
     * 记一条运行日志（POST /logs，{event, message}）。
     * 日志只是排查辅助：写失败一律吞掉，绝不能把原本成功的操作
     * 变成失败，也不能在本地服务已出问题时再叠一层报错。
     * 协程取消不是失败，照常抛出。message 写入前统一脱敏：
     * 调用方传进来的报错详情里可能夹带密钥形状的内容。
     */
    suspend fun logEvent(event: String, message: String, maxLength: Int = 1_000): Boolean =
        withContext(Dispatchers.IO) {
        try {
            request(
                "POST", "/logs",
                JSONObject().put("event", event)
                    .put("message", sanitizeLogText(message).take(maxLength)),
                timeoutMs = 5_000,
            )
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // 静默：记不上日志不打扰用户；返回 false 让闪退留痕等下次再报。
            false
        }
    }

    /**
     * 记日志的独立作用域：不挂在页面协程上，用户记日志途中切页/
     * 返回也不会把这条日志取消掉；也不阻塞调用方等它写完
     * （导入后先刷新列表、日志在后台慢慢记，就是靠它）。
     */
    private val logScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 后台记一条运行日志，立即返回；脱敏与吞错同 [logEvent]。 */
    fun logEventAsync(event: String, message: String) {
        logScope.launch { logEvent(event, message) }
    }

    suspend fun settings(): AppSettings = withContext(Dispatchers.IO) { parseSettings(JSONObject(request("GET", "/settings"))) }

    suspend fun putSettings(fields: JSONObject): AppSettings = withContext(Dispatchers.IO) { parseSettings(JSONObject(request("PUT", "/settings", fields))) }

    /**
     * TTS 合成（0.4.0）：后端拿本机密钥去服务商合成，前端只收音频。
     * 返回 mp3 字节；失败抛 ApiException，message 是可直接显示的中文原因。
     */
    suspend fun ttsSynthesize(characterId: Long?, text: String): ByteArray =
        withContext(Dispatchers.IO) {
            val body = JSONObject().put("text", text)
            if (characterId != null && characterId > 0) {
                body.put("character_id", characterId)
            }
            val o = JSONObject(request("POST", "/tts/synthesize", body, timeoutMs = 90_000))
            val b64 = o.optString("audio_base64")
            if (b64.isBlank()) throw ApiException("tts_empty", "语音服务商没返回音频，文字还在。")
            try {
                android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
            } catch (e: IllegalArgumentException) {
                throw ApiException("tts_empty", "语音音频读不出来，文字还在，再点一次。")
            }
        }

    /** 手动查天气（0.1.1）：双城市都查，结果在设置页可见。 */
    suspend fun weatherRefresh(): List<WeatherStatus> = withContext(Dispatchers.IO) { parseWeatherStatus(JSONObject(request("POST", "/weather/refresh", JSONObject()))) }

    // ---- 模型配置（多套：主用 + 备用） ----

    /** 全部模型配置，密钥只有掩码与是否已填。 */
    suspend fun modelProfiles(): List<ModelProfile> = withContext(Dispatchers.IO) { parseModelProfiles(request("GET", "/model-profiles")) }

    /**
     * 新增一套配置。fields: name/base_url/model，api_key 可选。
     * 后端回配置对象时解析它，只回确认/空体时返回 null，
     * 调用方随后重拉列表拿权威状态（含主用/备用标记）。
     */
    suspend fun createModelProfile(fields: JSONObject): ModelProfile? = withContext(Dispatchers.IO) { parseModelProfileResponse(request("POST", "/model-profiles", fields)) }

    /**
     * 改一套配置：name/base_url/model/is_primary/is_fallback 按需传，
     * api_key 不传表示不改已保存密钥。设主用/备用也走这里改标记。
     */
    suspend fun updateModelProfile(id: Long, fields: JSONObject): ModelProfile? = withContext(Dispatchers.IO) { parseModelProfileResponse(request("PUT", "/model-profiles/$id", fields)) }

    suspend fun deleteModelProfile(id: Long): Unit = withContext(Dispatchers.IO) {
        request("DELETE", "/model-profiles/$id")
    }

    /** 测试这套已保存配置能不能连通；要等远端接口，放宽超时。 */
    suspend fun testModelProfile(id: Long): ModelTestResult = withContext(Dispatchers.IO) { parseModelTestResult(
            request("POST", "/model-profiles/$id/test", JSONObject(), timeoutMs = 60_000)
        ) }

    /** 拉这套已保存配置在接口那边的可用模型名，供点选填入。 */
    suspend fun modelProfileModels(id: Long): List<String> = withContext(Dispatchers.IO) { parseModelNames(request("GET", "/model-profiles/$id/models", timeoutMs = 60_000)) }

    /** POST/PUT 响应容错：配置对象或 {profile:{...}} 包装，其余返回 null。 */
    private fun parseModelProfileResponse(text: String): ModelProfile? {
        val trimmed = text.trim()
        if (!trimmed.startsWith("{")) return null
        val o = runCatching { JSONObject(trimmed) }.getOrNull() ?: return null
        val inner = o.optJSONObject("profile") ?: o
        val parsed = runCatching { parseModelProfile(inner) }.getOrNull() ?: return null
        return parsed.takeIf { it.id != 0L || it.name.isNotBlank() }
    }

    suspend fun prefs(id: Long): CharacterPrefs = withContext(Dispatchers.IO) { parsePrefs(JSONObject(request("GET", "/characters/$id/prefs"))) }

    suspend fun putPrefs(id: Long, fields: JSONObject): CharacterPrefs = withContext(Dispatchers.IO) { parsePrefs(JSONObject(request("PUT", "/characters/$id/prefs", fields))) }

    suspend fun worldEntries(id: Long): List<WorldEntry> = withContext(Dispatchers.IO) {
        val arr = JSONArray(request("GET", "/characters/$id/world-entries"))
        return@withContext (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let(::parseWorldEntry) }
    }

    /** 独立导入酒馆世界书 JSON，返回 (导入数, 跳过重复数)。分级默认 L0。 */
    suspend fun importWorldBook(id: Long, book: JSONObject, level: String = "L0"): Pair<Int, Int> = withContext(Dispatchers.IO) {
        val body = JSONObject().put("book", book).put("level", level)
        val r = JSONObject(request("POST", "/characters/$id/world-entries/import", body))
        return@withContext r.optInt("imported") to r.optInt("skipped")
    }

    suspend fun createWorldEntry(id: Long, fields: JSONObject): WorldEntry = withContext(Dispatchers.IO) { parseWorldEntry(JSONObject(request("POST", "/characters/$id/world-entries", fields))) }

    suspend fun updateWorldEntry(entryId: Long, fields: JSONObject): WorldEntry = withContext(Dispatchers.IO) { parseWorldEntry(JSONObject(request("PUT", "/world-entries/$entryId", fields))) }

    suspend fun deleteWorldEntry(entryId: Long): Unit = withContext(Dispatchers.IO) {
        request("DELETE", "/world-entries/$entryId")
    }

    suspend fun memories(id: Long): MemoryGroups = withContext(Dispatchers.IO) { parseMemories(JSONObject(request("GET", "/characters/$id/memories"))) }

    /** 记忆纠正（0.1.0）：改内容/重要程度。 */
    suspend fun updateMemory(memoryId: Long, content: String, importance: Float): Unit = withContext(Dispatchers.IO) {
        request("PUT", "/memories/$memoryId",
            JSONObject().put("content", content).put("importance", importance.toDouble()))
    }

    suspend fun deleteMemory(memoryId: Long): Unit = withContext(Dispatchers.IO) {
        request("DELETE", "/memories/$memoryId")
    }

    // ---- 自定义状态字段 ----

    /** GET 返回数组 [{id, character_id, label, value, enabled, level}]。 */
    suspend fun statusFields(id: Long): List<CustomStatusField> = withContext(Dispatchers.IO) { parseCustomStatusFields(request("GET", "/characters/$id/status-fields")) }

    suspend fun createStatusField(id: Long, fields: JSONObject): CustomStatusField = withContext(Dispatchers.IO) {
        val text = request("POST", "/characters/$id/status-fields", fields)
        return@withContext parseStatusFieldResponse(text, fallbackId = 0, characterId = id, sent = fields)
    }

    suspend fun updateStatusField(fieldId: Long, fields: JSONObject): CustomStatusField = withContext(Dispatchers.IO) {
        val text = request("PUT", "/status-fields/$fieldId", fields)
        return@withContext parseStatusFieldResponse(text, fallbackId = fieldId, characterId = 0, sent = fields)
    }

    suspend fun deleteStatusField(fieldId: Long): Unit = withContext(Dispatchers.IO) {
        request("DELETE", "/status-fields/$fieldId")
    }

    /**
     * POST/PUT 契约返回字段对象；若后端只回空体/确认信息，
     * 用刚提交的 fields 拼一个对象兜底，页面不因响应形状崩。
     */
    private fun parseStatusFieldResponse(
        text: String,
        fallbackId: Long,
        characterId: Long,
        sent: JSONObject,
    ): CustomStatusField {
        val trimmed = text.trim()
        if (trimmed.startsWith("{")) {
            val parsed = runCatching {
                parseCustomStatusField(JSONObject(trimmed))
            }.getOrNull()
            if (parsed != null && (parsed.id != 0L || parsed.label.isNotBlank())) {
                return parsed.copy(
                    id = if (parsed.id != 0L) parsed.id else fallbackId,
                    characterId = if (parsed.characterId != 0L) {
                        parsed.characterId
                    } else characterId,
                )
            }
        }
        return CustomStatusField(
            id = fallbackId,
            characterId = characterId,
            label = sent.optSafeText("label").trim(),
            value = sent.optSafeText("value").trim(),
            enabled = sent.optFlexibleBoolean("enabled", true),
            level = normalizeLevel(sent.optSafeText("level")),
        )
    }

    // ---- 正则规则（仅剧场生效） ----

    suspend fun regexRules(id: Long): List<RegexRule> = withContext(Dispatchers.IO) {
        val arr = JSONArray(request("GET", "/characters/$id/regex-rules"))
        return@withContext (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let(::parseRegexRule) }
    }

    suspend fun createRegexRule(id: Long, fields: JSONObject): RegexRule = withContext(Dispatchers.IO) { parseRegexRule(JSONObject(request("POST", "/characters/$id/regex-rules", fields))) }

    suspend fun updateRegexRule(ruleId: Long, fields: JSONObject): RegexRule = withContext(Dispatchers.IO) { parseRegexRule(JSONObject(request("PUT", "/regex-rules/$ruleId", fields))) }

    suspend fun deleteRegexRule(ruleId: Long): Unit = withContext(Dispatchers.IO) {
        request("DELETE", "/regex-rules/$ruleId")
    }

    /** 导入正则规则数组，返回 (导入数, 跳过数, 语法不支持数)。 */
    suspend fun importRegexRules(id: Long, rules: JSONArray): Triple<Int, Int, Int> = withContext(Dispatchers.IO) {
        val body = JSONObject().put("rules", rules)
        val r = JSONObject(request("POST", "/characters/$id/regex-rules/import", body))
        return@withContext Triple(
            r.optInt("imported"), r.optInt("skipped"), r.optInt("unsupported"),
        )
    }

    // ---- 主动消息与日记 ----

    /** 让角色主动找用户。force=false 时后端按频率与间隔决定是否发。等模型，放宽超时。 */
    suspend fun proactive(id: Long, force: Boolean): ProactiveResult = withContext(Dispatchers.IO) {
        val body = JSONObject().put("local_time", localTimeNow()).put("force", force)
        return@withContext parseProactive(
            JSONObject(request("POST", "/characters/$id/proactive", body, timeoutMs = BACKGROUND_TIMEOUT_MS))
        )
    }

    suspend fun diaries(id: Long): List<DiaryItem> = withContext(Dispatchers.IO) {
        val arr = JSONArray(request("GET", "/characters/$id/diaries?tz_offset_minutes=${tzOffsetMinutes()}"))
        return@withContext (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let(::parseDiary) }
    }

    /** 写今天的日记；今天已写过时 created=false，diary 为已有那篇。 */
    suspend fun generateDiary(id: Long, force: Boolean = false): DiaryGenerateResult = withContext(Dispatchers.IO) {
        val body = JSONObject().put("local_time", localTimeNow()).put("force", force)
        return@withContext parseDiaryGenerate(
            JSONObject(
                request("POST", "/characters/$id/diaries/generate", body, timeoutMs = BACKGROUND_TIMEOUT_MS)
            )
        )
    }

    // ---------- 插件地基（plugin 分支） ----------

    /**
     * 已装扩展包列表。[summary]=true 时带 ?summary=1：计数类页面
     * （「我」页只看装了几个、各分类几个）让后端省掉 contents/manifest
     * 大字段；解析仍走同一套容错，summary 响应缺的字段按空/0 处理，
     * 计数认 counts。需要主题/模板明细的页面用默认全量。
     */
    suspend fun plugins(summary: Boolean = false): List<InstalledPluginInfo> = withContext(Dispatchers.IO) { parsePluginList(
            JSONObject(request("GET", if (summary) "/plugins?summary=1" else "/plugins"))
        ) }

    /**
     * 内容包预览。[attachments] 是图片附件（base64），[markdownFiles]
     * 是 MD 内容文件（[{path, content}] 文本，后端 markdown_files
     * 契约）；两者分开送，MD 不进 attachments。null = 没带（JSON
     * 导入），空数组 = zip 里没有这类文件。
     */
    suspend fun pluginPreview(
        pkg: JSONObject, attachments: JSONArray? = null,
        markdownFiles: JSONArray? = null,
    ): PluginPreview = withContext(Dispatchers.IO) {
        val body = JSONObject().put("package", pkg)
        if (attachments != null) body.put("attachments", attachments)
        if (markdownFiles != null) body.put("markdown_files", markdownFiles)
        return@withContext parsePluginPreview(
            JSONObject(request("POST", "/plugins/preview", body, timeoutMs = 60_000))
        )
    }

    suspend fun pluginInstall(
        pkg: JSONObject, enableInstructions: List<String>, attachments: JSONArray? = null,
        // 0.2.0：MD 内容文件文本数组（markdown_files），与预览同份；
        // 安装时后端重新展开校验，漏带会装成没有 MD 内容的包。
        markdownFiles: JSONArray? = null,
        // 0.2.0：导入确认页勾选的 TA；装完只对这些 TA 生效，
        // 空数组 = 对谁都不生效（不替用户全开）。
        enabledCharacterIds: List<Long> = emptyList(),
    ): Unit = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("package", pkg)
            .put("enable_instructions", org.json.JSONArray(enableInstructions))
            .put("enabled_character_ids", org.json.JSONArray(enabledCharacterIds))
        // zip 导入带 attachments 整包替换附件；JSON 导入不带，保留已有附件。
        if (attachments != null) body.put("attachments", attachments)
        if (markdownFiles != null) body.put("markdown_files", markdownFiles)
        request("POST", "/plugins/install", body, timeoutMs = 120_000)
        invalidateTheaterCache()
    }

    /** 场景图附件字节（选场景/演出显示）；失败返回 null，界面不显示图即可。 */
    suspend fun pluginAttachment(pluginId: String, path: String): ByteArray? = withContext(Dispatchers.IO) {
        if (pluginId.isBlank() || path.isBlank()) return@withContext null
        val encodedId = java.net.URLEncoder.encode(pluginId, "UTF-8")
        val encodedPath = java.net.URLEncoder.encode(path, "UTF-8")
        val o = JSONObject(
            request("GET", "/plugins/$encodedId/attachment?path=$encodedPath", timeoutMs = 30_000)
        )
        val b64 = o.optString("data_base64")
        if (b64.isBlank()) return@withContext null
        return@withContext android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
    }

    /**
     * 角色扩展预览（0.1.10）：只校验不落库。[body] 由
     * PluginZip.CharacterResult.bodyJson() 组装，含 manifest_raw、
     * checksums、可选 avatar_base64 与 markdown_files（0.2.0 MD
     * 内容文件文本数组）；入住时同一份 body 复制后补确认项，
     * markdown_files 随之一起送，不另组装。
     */
    suspend fun characterExtensionPreview(body: JSONObject): com.tazai.app.data.CharacterExtensionPreview = withContext(Dispatchers.IO) { com.tazai.app.data.parseCharacterExtensionPreview(
            JSONObject(request("POST", "/extensions/character/preview", body, timeoutMs = 60_000))
        ) }

    /** 角色扩展确认入住：创建新 TA，返回新角色详情。 */
    suspend fun characterExtensionInstall(body: JSONObject): JSONObject = withContext(Dispatchers.IO) { JSONObject(request("POST", "/extensions/character/install", body, timeoutMs = 120_000)) }

    /** 角色分层查看（0.1.11）。 */
    suspend fun characterLayers(id: Long): com.tazai.app.data.CharacterLayersInfo = withContext(Dispatchers.IO) { com.tazai.app.data.parseCharacterLayers(
            JSONObject(request("GET", "/characters/$id/layers"))
        ) }

    suspend fun putCharacterLayer(
        id: Long, key: String, text: String? = null, enabled: Boolean? = null,
    ): com.tazai.app.data.CharacterLayersInfo = withContext(Dispatchers.IO) {
        val body = JSONObject()
        if (text != null) body.put("text", text)
        if (enabled != null) body.put("enabled", enabled)
        return@withContext com.tazai.app.data.parseCharacterLayers(
            JSONObject(request("PUT", "/characters/$id/layers/$key", body))
        )
    }

    suspend fun pluginUninstall(id: String): Unit = withContext(Dispatchers.IO) {
        request("DELETE", "/plugins/${java.net.URLEncoder.encode(id, "UTF-8")}")
        invalidateTheaterCache()
    }

    suspend fun pluginExport(id: String): JSONObject = withContext(Dispatchers.IO) { JSONObject(
        request("GET", "/plugins/${java.net.URLEncoder.encode(id, "UTF-8")}/export")
    ) }

    suspend fun pluginSetInstructions(id: String, enableInstructions: List<String>): Unit = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("enable_instructions", org.json.JSONArray(enableInstructions))
        request(
            "PUT",
            "/plugins/${java.net.URLEncoder.encode(id, "UTF-8")}/instructions",
            body,
        )
    }

    suspend fun pluginSetCharacterEnabled(id: String, characterId: Long, enabled: Boolean): Unit = withContext(Dispatchers.IO) {
        request(
            "PUT",
            "/plugins/${java.net.URLEncoder.encode(id, "UTF-8")}/characters/$characterId",
            JSONObject().put("enabled", enabled),
        )
    }

    suspend fun pluginApplyStatusTemplate(
        id: String, templateId: String, characterId: Long,
    ): Pair<Int, Int> = withContext(Dispatchers.IO) {
        val body = JSONObject()
            .put("template_id", templateId)
            .put("character_id", characterId)
        val out = JSONObject(
            request(
                "POST",
                "/plugins/${java.net.URLEncoder.encode(id, "UTF-8")}/status-template/apply",
                body,
            )
        )
        return@withContext out.optInt("added", 0) to out.optInt("skipped", 0)
    }
}
