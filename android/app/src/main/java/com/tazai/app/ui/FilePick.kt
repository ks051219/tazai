package com.tazai.app.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.os.Build
import android.provider.MediaStore
import android.content.ContentValues
import android.os.Environment
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.platform.LocalContext
import android.net.Uri
import androidx.activity.result.ActivityResultLauncher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException

/** 导入文件大小上限：20MB。酒馆卡/世界书/正则/头像都远小于这个数。 */
const val MAX_IMPORT_BYTES: Int = 20 * 1024 * 1024

/** 备份可能带长聊天记录，给宽一点：50MB。 */
const val MAX_BACKUP_BYTES: Int = 50 * 1024 * 1024

/** 角色卡、世界书、正则和备份的通用可选类型，覆盖常见下载来源给出的 MIME。 */
val DOCUMENT_PICKER_MIME_TYPES: Array<String> = arrayOf(
    "application/json",
    "text/plain",
    "application/octet-stream",
    "image/png",
    "image/jpeg",
    "image/webp",
)

/**
 * 插件包：JSON 或 zip 容器（0.1.9），具体 MIME 优先、通配兜底。
 * 0.2.0 内容可为 Markdown 文档（混合格式，manifest 仍 JSON，
 * 打包在 zip 里）；选择器也放行 Markdown 的常见 MIME，
 * 单个 .md 文件选进来会明示要选打包好的 zip，不硬装。
 */
val PLUGIN_PICKER_MIME_TYPES: Array<String> = arrayOf(
    "application/json",
    "application/zip",
    "application/x-zip-compressed",
    "application/octet-stream",
    "text/plain",
    "text/markdown",
    "text/x-markdown",
)

/** 头像只选图片，避免把 JSON 等无关文件混进图片选择器。 */
val IMAGE_PICKER_MIME_TYPES: Array<String> = arrayOf("image/*")

/**
 * 安全打开系统文件选择器。
 *
 * 先用具体 MIME：部分荣耀机型的 DocumentsUI 对 OpenDocument 的
 * 通配类型匹配不稳定，会直接抛 ActivityNotFoundException，表现为
 * 「没有可用的文件管理器」；具体类型是 0.0.6 前可正常打开的路径。
 * 若具体类型也找不到选择器，再用通配类型做通用兜底。两种都
 * 失败才提示，绝不让点一下就闪退。返回是否成功打开。
 */
internal fun pickerMimeAttempts(
    preferredMimeTypes: Array<String>,
): List<Array<String>> = listOf(preferredMimeTypes, arrayOf("*/*"))
    .distinctBy { it.joinToString("\u0000") }

fun ActivityResultLauncher<Array<String>>.launchPickerSafely(
    showMessage: (String) -> Unit,
    preferredMimeTypes: Array<String> = DOCUMENT_PICKER_MIME_TYPES,
): Boolean {
    for (mimeTypes in pickerMimeAttempts(preferredMimeTypes)) {
        try {
            launch(mimeTypes)
            return true
        } catch (_: ActivityNotFoundException) {
            // 当前 MIME 没有匹配的选择器，继续尝试下一种。
        } catch (_: RuntimeException) {
            break
        }
    }
    showMessage(t("打不开文件选择器，这台手机上可能没有可用的文件管理器。换个方式再试。"))
    return false
}

/**
 * 在 IO 线程流式读文件，超过上限立刻停并给中文提示，
 * 避免把超大文件整块读进内存把应用撑崩。
 */
suspend fun readUriBytesBounded(
    context: Context,
    uri: Uri,
    maxBytes: Int = MAX_IMPORT_BYTES,
    tooLargeMessage: String = t("这个文件太大了（超过 20MB），不像一张角色卡。请重新选一个。"),
): ByteArray = withContext(Dispatchers.IO) {
    try {
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IllegalArgumentException(t("读不到这个文件，可能已被移动或删除。请重新选一个。"))
        input.use { stream ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(64 * 1024)
            var total = 0
            while (true) {
                val read = stream.read(buffer)
                if (read < 0) break
                total += read
                if (total > maxBytes) throw IllegalArgumentException(tooLargeMessage)
                out.write(buffer, 0, read)
            }
            out.toByteArray()
        }
    } catch (e: IllegalArgumentException) {
        throw e
    } catch (e: SecurityException) {
        // 权限被收回/文件来自已卸载应用等：给中文提示，绝不把原始异常抛给界面。
        throw IllegalArgumentException(t("没有权限读这个文件，可能已被移动或删除。请重新选一个。"))
    } catch (e: IOException) {
        throw IllegalArgumentException(t("读这个文件时出错了，可能文件损坏或存储不可用。换一个再试。"))
    }
}

/**
 * 在 IO 线程把文本写到用户选的位置（导出备份）。
 * 写失败（无权限/空间不足/位置不可用）一律翻成中文提示，不闪退。
 */
suspend fun writeUriTextSafely(context: Context, uri: Uri, text: String) {
    withContext(Dispatchers.IO) {
        try {
            val out = context.contentResolver.openOutputStream(uri, "wt")
                ?: throw IllegalArgumentException(t("写不进这个位置，换个文件夹再试。"))
            out.use { stream ->
                stream.write(text.toByteArray(Charsets.UTF_8))
                stream.flush()
            }
        } catch (e: IllegalArgumentException) {
            throw e
        } catch (e: SecurityException) {
            throw IllegalArgumentException(t("没有权限写这个位置，换个文件夹再试。"))
        } catch (e: IOException) {
            throw IllegalArgumentException(
                t("写文件失败，可能是存储空间不够或位置不可用。检查后换个位置再试。")
            )
        }
    }
}

/** 限大小读文本文件（世界书/正则/备份 JSON）。 */
suspend fun readUriTextBounded(
    context: Context,
    uri: Uri,
    maxBytes: Int = MAX_IMPORT_BYTES,
    tooLargeMessage: String = t("这个文件太大了（超过 20MB），请确认选对了文件。"),
): String = readUriBytesBounded(context, uri, maxBytes, tooLargeMessage)
    .toString(Charsets.UTF_8)


/**
 * 全局文件选择宿主：整个应用只注册两个 launcher（选文件 + 新建文件），
 * 在根部以稳定 key 常驻，不随页面进出反复注册/注销。
 *
 * 背景：0.0.10 在荣耀机上点「选择文件」抛
 * IllegalArgumentException(Can only use lower 16 bits for requestCode)。
 * 根因是 biometric 1.1.0 间接锁定的旧 fragment 与 activity 1.9.2 的
 * ActivityResultRegistry 分配的 requestCode 冲突（原项目《面具·对话》
 * 已用 fragment-ktx 1.8.3 修复，本版同步）。同时把各页面各自注册的
 * launcher 收敛为全局两个、稳定 key，避免注册数量随导航增长。
 */
class FilePickerController internal constructor() {
    internal var pickLauncher: ActivityResultLauncher<Array<String>>? = null
    internal var createLauncher: ActivityResultLauncher<String>? = null
    internal var appContext: Context? = null
    internal var pendingPick: ((Uri) -> Unit)? = null
    internal var pendingCreate: PendingCreate? = null

    internal class PendingCreate(
        val onCreated: (Uri) -> Unit,
        val onCancelled: () -> Unit,
    )

    internal fun pick(
        mimeTypes: Array<String>,
        onPicked: (Uri) -> Unit,
        showMessage: (String) -> Unit,
    ) {
        val launcher = pickLauncher
        if (launcher == null) {
            showMessage(t("文件选择还没准备好，请稍后再试。"))
            return
        }
        pendingPick = onPicked
        // 具体 MIME 优先、*/* 兜底（launchPickerSafely 内部按
        // pickerMimeAttempts 依次尝试）：荣耀机型 DocumentsUI 对
        // 通配类型匹配不稳定，直接 */* 可能打不开选择窗口。
        // 两种都失败时它已给中文提示，这里只清掉待选回调。
        if (!launcher.launchPickerSafely(showMessage, mimeTypes)) {
            pendingPick = null
        }
    }

    internal fun create(
        fileName: String,
        onCreated: (Uri) -> Unit,
        onCancelled: () -> Unit,
        showMessage: (String) -> Unit,
    ) {
        val launcher = createLauncher
        if (launcher == null) {
            showMessage(t("文件选择还没准备好，请稍后再试。"))
            onCancelled()
            return
        }
        pendingCreate = PendingCreate(onCreated, onCancelled)
        runCatching { launcher.launch(fileName) }
            .onFailure {
                pendingCreate = null
                // 选择器打不开时兜底写系统「下载」目录，导出不至于完全没路。
                val context = appContext
                val uri = if (context != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    runCatching {
                        val values = ContentValues().apply {
                            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                            put(MediaStore.Downloads.MIME_TYPE, "application/json")
                            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                        }
                        context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    }.getOrNull()
                } else null
                if (uri != null) {
                    showMessage(t("文件选择器打不开，备份会直接存到手机「下载」文件夹。"))
                    onCreated(uri)
                } else {
                    showMessage(t("打不开文件选择窗口，请再试一次。"))
                    onCancelled()
                }
            }
    }
}

private val LocalFilePickerController =
    staticCompositionLocalOf<FilePickerController?> { null }

/** 根部宿主：稳定 key 下只注册选文件、新建文件两个 launcher。 */
@Composable
fun FilePickerHost(content: @Composable () -> Unit) {
    val controller = remember { FilePickerController() }
    val context = LocalContext.current
    key("tazai-global-file-picker") {
        val pickLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.OpenDocument()
        ) { uri ->
            val callback = controller.pendingPick
            controller.pendingPick = null
            if (uri != null) callback?.invoke(uri)
        }
        val createLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("application/json")
        ) { uri ->
            val pending = controller.pendingCreate
            controller.pendingCreate = null
            if (uri == null) pending?.onCancelled?.invoke()
            else pending?.onCreated?.invoke(uri)
        }
        SideEffect {
            controller.pickLauncher = pickLauncher
            controller.createLauncher = createLauncher
            controller.appContext = context.applicationContext
        }
    }
    CompositionLocalProvider(LocalFilePickerController provides controller) {
        content()
    }
}

/**
 * 文件选择：不再在每个页面注册 launcher，统一走全局宿主的单个
 * OpenDocument。把调用方给的具体 MIME 原样交给宿主，宿主先用
 * 具体类型打开、找不到选择器再用通配类型兜底（见 launchPickerSafely），
 * 不要在这里提前压成通配类型，那会绕过荣耀机型的具体类型路径。
 */
@Composable
fun rememberSafeFilePicker(
    showMessage: (String) -> Unit,
    mimeTypes: Array<String> = DOCUMENT_PICKER_MIME_TYPES,
    onPicked: (Uri) -> Unit,
): () -> Unit {
    val controller = LocalFilePickerController.current
    val picked = rememberUpdatedState(onPicked)
    val msg = rememberUpdatedState(showMessage)
    return {
        if (controller == null) {
            msg.value(t("文件选择还没准备好，请稍后再试。"))
        } else {
            controller.pick(mimeTypes, picked.value, msg.value)
        }
        Unit
    }
}

/** 导出：走全局宿主的单个 CreateDocument("application/json")。 */
@Composable
fun rememberSafeFileCreator(
    showMessage: (String) -> Unit,
    onCreated: (Uri) -> Unit,
    onCancelled: () -> Unit = {},
): (String) -> Unit {
    val controller = LocalFilePickerController.current
    val created = rememberUpdatedState(onCreated)
    val cancelled = rememberUpdatedState(onCancelled)
    val msg = rememberUpdatedState(showMessage)
    return { fileName: String ->
        if (controller == null) {
            msg.value(t("文件选择还没准备好，请稍后再试。"))
            cancelled.value()
        } else {
            controller.create(fileName, created.value, cancelled.value, msg.value)
        }
        Unit
    }
}
