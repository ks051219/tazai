package com.tazai.app

import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.fragment.app.FragmentActivity
import com.tazai.app.ui.TazaiApp

/** FragmentActivity：应用锁的 BiometricPrompt 需要它做宿主。 */
class MainActivity : FragmentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        // 崩溃留痕（0.0.21）：闪退前把堆栈写进 filesDir/crash.log，
        // 下次启动 App 上报到运行日志再删除——查闪退要有证据，
        // 不能靠猜。写完照常交给系统默认处理（应用退出）。
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                java.io.File(filesDir, "crash.log").writeText(
                    android.util.Log.getStackTraceString(error).take(8000),
                )
            }
            previous?.uncaughtException(thread, error)
        }
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { TazaiApp() }
    }
}
