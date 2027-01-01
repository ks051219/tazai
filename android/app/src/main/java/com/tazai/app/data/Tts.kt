package com.tazai.app.data

import android.content.Context
import android.media.MediaPlayer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest

/**
 * TTS 语音消息（0.4.0）：合成走后端（密钥不出后端），音频缓存到
 * 本机 filesDir/tts-cache，同一条消息同一音色只合成一次、不重复计费。
 * 缓存键含服务商/模型/音色/角色/文本，换音色自然换文件。
 * 哪条消息「带语音」记在本机偏好里（messageId 集合），文字始终保留，
 * 合成失败只提示原因、降级纯文字。
 */
object Tts {
    private const val PREFS = "tts_voice"
    private const val KEY_VOICED = "voiced_message_ids"

    private var player: MediaPlayer? = null
    @Volatile
    var playingKey: String = ""
        private set

    fun cacheDir(context: Context): File =
        File(context.filesDir, "tts-cache").apply { mkdirs() }

    /** 缓存键（纯函数可单测）：不含密钥，只含决定声音的几项。 */
    fun cacheKey(
        provider: String,
        model: String,
        voice: String,
        characterId: Long,
        text: String,
    ): String {
        val raw = listOf(provider, model, voice, characterId.toString(), text)
            .joinToString("\u0001")
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    fun cacheFile(context: Context, key: String): File =
        File(cacheDir(context), "$key.mp3")

    fun isVoiced(context: Context, messageId: Long): Boolean =
        messageId > 0 && voicedIds(context).contains(messageId.toString())

    fun markVoiced(context: Context, messageId: Long) {
        if (messageId <= 0) return
        val ids = voicedIds(context).toMutableSet()
        ids.add(messageId.toString())
        // 只留最近 2000 条标记，防偏好无限涨；音频文件本身还在缓存里。
        val trimmed = if (ids.size > 2000) ids.drop(ids.size - 2000).toSet() else ids
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putStringSet(KEY_VOICED, trimmed).apply()
    }

    private fun voicedIds(context: Context): Set<String> =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getStringSet(KEY_VOICED, emptySet()) ?: emptySet()

    /**
     * 拿到这条消息的音频文件：有缓存直接用，没有才合成并落缓存。
     * [settings] 提供服务商/模型/默认音色拼缓存键；角色音色优先。
     */
    suspend fun ensureAudio(
        context: Context,
        settings: AppSettings,
        characterId: Long,
        characterVoice: String,
        text: String,
    ): File = withContext(Dispatchers.IO) {
        val voice = characterVoice.trim().ifBlank { settings.ttsVoice.trim() }
        val key = cacheKey(
            settings.ttsProvider, settings.ttsModel, voice, characterId, text,
        )
        val file = cacheFile(context, key)
        if (file.exists() && file.length() > 0) return@withContext file
        val bytes = Api.ttsSynthesize(characterId.takeIf { it > 0 }, text)
        // 先写临时文件再改名，合成中断不留半截缓存冒充成功。
        val tmp = File(cacheDir(context), "$key.tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(file)) {
            tmp.copyTo(file, overwrite = true)
            tmp.delete()
        }
        pruneCache(context)
        file
    }

    /** 缓存封顶约 200 个文件，删最旧的，防长期占用空间。 */
    private fun pruneCache(context: Context) {
        runCatching {
            val files = cacheDir(context)
                .listFiles { f -> f.name.endsWith(".mp3") }
                ?.sortedBy { it.lastModified() } ?: return
            if (files.size > 200) {
                files.take(files.size - 200).forEach { it.delete() }
            }
        }
    }

    /** 播放/停止：再点同一条停下，点别的切换。播完自动清状态。 */
    fun togglePlay(file: File, key: String, onDone: () -> Unit) {
        if (playingKey == key) {
            stop()
            onDone()
            return
        }
        stop()
        val mp = MediaPlayer()
        player = mp
        playingKey = key
        runCatching {
            mp.setDataSource(file.absolutePath)
            mp.setOnCompletionListener {
                if (playingKey == key) playingKey = ""
                runCatching { mp.release() }
                if (player === mp) player = null
                onDone()
            }
            mp.setOnErrorListener { _, _, _ ->
                if (playingKey == key) playingKey = ""
                runCatching { mp.release() }
                if (player === mp) player = null
                onDone()
                true
            }
            mp.prepare()
            mp.start()
        }.onFailure {
            playingKey = ""
            runCatching { mp.release() }
            if (player === mp) player = null
            onDone()
            throw it
        }
    }

    fun stop() {
        runCatching { player?.stop() }
        runCatching { player?.release() }
        player = null
        playingKey = ""
    }
}
