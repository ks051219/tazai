plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// 固定签名密钥：CI 由 secret 还原到这个路径，本地构建也必须用同一把，
// 否则产出的 APK 签名不同、无法覆盖安装，用户卸载重装会丢数据。
val fixedDebugKeystore =
    file("${System.getProperty("user.home")}/.android/debug.keystore")

android {
    namespace = "com.tazai.app"
    compileSdk = 35

    defaultConfig {
        // 正式包名（2026-12-29 plugin 合并回主线时由测试包名换回）。
        // namespace 保持 com.tazai.app 不变（Kotlin 包名/JNI/寄存器脚本依赖它）。
        applicationId = "com.tazai.app"
        minSdk = 26
        targetSdk = 35
        // 版本号规则：从 0.0.1 开始；小版本末位 +1（0.0.1→0.0.2），
        // 大版本中间位 +1、末位归零（→0.1.0）。版本号逢10进1：0.2.9 下一版 0.3.0，不出现 0.2.10（0.2.10 为规则定版前已发）。versionCode 每次构建递增。
        versionCode = 74
        versionName = "0.4.0"
        ndk {
            abiFilters.add("arm64-v8a")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
    testOptions { unitTests.isReturnDefaultValues = true }

    signingConfigs {
        getByName("debug") {
            // CI 把固定调试密钥还原到 ~/.android/debug.keystore。
            // 显式指定路径，避免 AGP 因 ANDROID_USER_HOME 等环境差异
            // 改用 runner 自带/新生成的随机调试密钥，导致无法覆盖安装。
            // 文件不存在时不在这里静默回退：打包类任务会在执行前
            // 被下方校验拦下并明确报错（单测/同步不受影响）。
            if (fixedDebugKeystore.exists()) {
                storeFile = fixedDebugKeystore
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    buildTypes {
        // 出货包走 assembleDebug + 固定 debug 签名（覆盖安装靠它，签名不变）；
        // 0.1.17 起关掉 debuggable，出货包不再可被调试器附加。
        // R8/资源收缩不启用，避免混淆改名影响 JNI 与反射形状。
        debug {
            isDebuggable = false
            isMinifyEnabled = false
            isShrinkResources = false
        }
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.2")
    // 修复 biometric 1.1.0 间接锁定旧 fragment 与 activity 1.9.2 的
    // requestCode 冲突（Can only use lower 16 bits for requestCode，
    // 文件选择器一打开就抛错）。与原项目《面具·对话》同一修复。
    implementation("androidx.fragment:fragment-ktx:1.8.3")
    implementation(platform("androidx.compose:compose-bom:2024.09.02"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("androidx.biometric:biometric:1.1.0")
    testImplementation("junit:junit:4.13.2")
    // 本地单测里 Android 自带 org.json 是空桩（returnDefaultValues），
    // 解析恒返回空；用真实 JSON 库让 parseLatestUpdate 等纯函数可测。
    testImplementation("org.json:json:20240303")
}

// 签名防线（M4）：只要本次构建会产出安装包（assemble/bundle/package/
// validateSigning，debug 与 release 都算——正式发布的包走 assembleDebug
// + debug 签名配置，只拦 release 拦不住真正发出去的包），固定密钥
// 缺失就直接报错，绝不静默回退 AGP 默认调试密钥产出异签名 APK。
// CI 在跑任何 gradle 命令前已把 secret 还原到 fixedDebugKeystore，
// 文件存在、本校验不触发；本地跑单测/IDE 同步不含打包任务，不受影响。
val appProject = project
gradle.taskGraph.whenReady {
    val packaging = allTasks.any { task ->
        task.project == appProject && (
            task.name.startsWith("assemble") ||
                task.name.startsWith("bundle") ||
                task.name.startsWith("package") ||
                task.name.startsWith("validateSigning")
            )
    }
    if (packaging && !fixedDebugKeystore.exists()) {
        throw org.gradle.api.GradleException(
            "固定签名密钥缺失：找不到 ${fixedDebugKeystore.absolutePath}。" +
                "没有它构建出的 APK 会用随机调试密钥签名，无法覆盖安装、" +
                "卸载重装会丢数据，所以已停止打包。" +
                "请把固定调试密钥放到该路径（CI 由仓库 secret DEBUG_KEYSTORE_B64 还原）后重试；" +
                "只跑单元测试不需要密钥。"
        )
    }
}
