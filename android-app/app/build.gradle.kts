import java.io.FileInputStream
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.google.devtools.ksp")
}

// 正式签名：将 keystore.properties.example 复制为 keystore.properties（不要提交）。
// 文件不存在时 release 仍是未签名包（CI/临时环境不会因此构建失败）。
val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) {
        FileInputStream(keystorePropsFile).use { load(it) }
    }
}
// 高德 Key：-P 参数优先，其次 local.properties（仅本机，不入库）
val localPropsFile = rootProject.file("local.properties")
val localProps = Properties().apply {
    if (localPropsFile.exists()) {
        FileInputStream(localPropsFile).use { load(it) }
    }
}
fun propOrLocal(name: String): String =
    ((project.findProperty(name) as String?) ?: "").trim()
        .ifEmpty { localProps.getProperty(name, "").trim() }

val amapKey = propOrLocal("AMAP_KEY")
val amapWebKey = propOrLocal("AMAP_WEB_KEY")
// 地图构建模式（-PMAP_MODE=auto|full|lite）：
//   auto  默认：配置了 AMAP_KEY 就构建完整地图包；没有 Key 才走无地图轻量包。
//   full  显式要求完整地图包；没有 AMAP_KEY 直接报错，不会静默降级。
//   lite  显式轻量化：即使配置了 AMAP_KEY，也不打包地图 SDK、不申请定位权限。
// 部署平台会在构建前用高德 REST 接口校验 Key 的平台与可调用性，再决定传入的 MAP_MODE。
val requestedMapMode = ((project.findProperty("MAP_MODE") as String?) ?: "").trim().lowercase()
val mapMode = when (requestedMapMode) {
    "", "auto" -> if (amapKey.isNotBlank()) "full" else "lite"
    "full", "lite" -> requestedMapMode
    else -> throw GradleException("MAP_MODE 只能是 auto / full / lite，当前为：$requestedMapMode")
}
if (mapMode == "full" && amapKey.isBlank()) {
    throw GradleException("MAP_MODE=full 需要提供 AMAP_KEY（local.properties 或 -PAMAP_KEY=...）；如需无地图包请显式使用 -PMAP_MODE=lite")
}
val hasMap = mapMode == "full"
// 轻量包不把 Key 写进 BuildConfig / 清单；切回全量时重新读取本机 Key。
val buildAmapKey = if (hasMap) amapKey else ""
val buildAmapWebKey = if (hasMap) amapWebKey else ""
if (mapMode == "lite" && amapKey.isNotBlank()) {
    logger.lifecycle("MAP_MODE=lite：已检测到 AMAP_KEY，但按轻量化构建，不打包地图 SDK / 不申请定位")
}
if (hasMap && amapWebKey.isBlank()) {
    logger.warn("AMAP_KEY 已配置，但 AMAP_WEB_KEY 为空：地图可用，逆地理地址解析不可用")
}

android {
    namespace = "com.todaylink.app"
    compileSdk = 34

    defaultConfig {
        // 包名后缀：真机测试用。-PAPP_ID_SUFFIX=.qa 会装出一个可并存的 QA 包，
        // 用来验登录页/服务器配置而不影响手机上已经登录的正式包（DataStore / 会话 / 定位互不干扰）。
        // 默认空字符串 → 正式包名不变。
        val appIdSuffix = (project.findProperty("APP_ID_SUFFIX") as String?) ?: ""
        applicationId = "com.todaylink.app$appIdSuffix"
        // 同名的 app_name 资源已存在，不能再用 resValue 覆盖（会 Duplicate resources），
        // 所以走 manifest 占位符；不带后缀时仍是 "TodayLink"，正式包行为不变。
        manifestPlaceholders["appLabel"] = if (appIdSuffix.isBlank()) "TodayLink" else "TodayLink QA"
        minSdk = 26
        targetSdk = 34
        // 版本号唯一来源：改这里即可，设置页「关于」直接读 APK 清单展示
        //
        // ★ 正式版本序列从 1.0.0 (1) 开始。
        //   早期迭代版本使用 debug 签名，未对外发布。
        //   每发一版 name 与 code 各 +1。
        //
        //   ⚠ 正式包与 debug 包签名不同：设备上装着 debug 包的，必须先卸载才能装正式包。
        //
        //   需要临时出高版本调试包时用命令行覆盖，不改本文件：
        //     ./gradlew assembleDebug -PVERSION_CODE=99 -PVERSION_NAME=9.9.9-debug
        //
        // 历史（debug 序列）：
        // 1.0.6 多设备共享账号 + 机型采集 | 1.0.7 存活自检 + 失联通知
        // 1.0.8 通知尊重勿扰 | 1.0.9 保活加固（闹钟 + JobScheduler）
        // 1.0.10 与服务端对齐、改比协议号 | 1.0.15 主设备口径 + 切换主设备
        // 1.0.16 聊天本地优先 | 1.0.17 定位质量 + 登录页服务器可配
        // 1.0.18 设备标识稳定化 + 自适应采样 | 1.0.19 应用内更新
        // 1.0.20 更新链路自检版 | 1.0.21(未发) 检查后自动弹窗 + 认回缓存包
        versionCode = (project.findProperty("VERSION_CODE") as String?)?.toIntOrNull() ?: 80
        versionName = (project.findProperty("VERSION_NAME") as String?) ?: "v1.6.6.20261218"
        vectorDrawables { useSupportLibrary = true }
        // 地图 Key 使用高德地图开放平台（lbs.amap.com）的 Key，从 local.properties / -PAMAP_KEY 读取，避免硬编码进仓库
        // 注意：高德的 Key 是「按服务平台绑定」的，一个 Key 只能属于一个平台。
        //   AMAP_KEY     → 高德开放平台「Android 平台」Key，给高德地图 SDK（清单里的 com.amap.api.v2.apikey）用
        //   AMAP_WEB_KEY → 服务平台选「Web 服务」，给 AddressResolver 的 restapi 逆地理编码用
        // 拿 Android 的 Key 去调 restapi.amap.com 会返回 USERKEY_PLAT_NOMATCH，
        // 表现就是地址永远解析不出来、界面只能退化显示经纬度。
        // 构建期能力开关：full = 完整地图包（含定位权限 / 地图 UI / 定位采集 / AMap SDK）；
        // lite = 无地图轻量包（不包含上述能力）。
        manifestPlaceholders["amapKey"] = buildAmapKey
        buildConfigField("String", "AMAP_KEY", "\"$buildAmapKey\"")
        buildConfigField("String", "AMAP_WEB_KEY", "\"$buildAmapWebKey\"")
        buildConfigField("boolean", "HAS_MAP", hasMap.toString())
        buildConfigField("String", "MAP_MODE", "\"$mapMode\"")
        /*
         * 1.5.0：安装包里不再内置任何服务器地址。
         *
         * 之前默认写死业务服务器，任何人反编译 APK 就能拿到地址和分发站 ——
         * 可减少不必要的信息暴露。
         * 现在第一次启动必须由使用者自己填地址（ServerSetupScreen），
         * 地址只存在于本机 DataStore，不上传、不写日志。
         * 调试时仍可用 -PSERVER_URL=... 预置。
         */
        buildConfigField(
            "String",
            "SERVER_URL",
            "\"${(project.findProperty("SERVER_URL") as String?) ?: ""}\"",
        )
    }

    buildFeatures {
        buildConfig = true
    }

    signingConfigs {
        create("release") {
            if (keystorePropsFile.exists()) {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            // 1.5.4：正式包开启 R8 混淆 + 资源裁剪，并剥离 Log
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (keystorePropsFile.exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
            // 上架合规：正式包必须关闭调试（默认已是 false，这里显式写死，防止被 flavor 覆盖）
            isDebuggable = false
        }
    }

    /*
     * 构建期分流（单 variant，无 flavor，输出路径不变）：
     * - MAP_MODE=full（有 AMAP_KEY，或显式指定）：src/mapFull（地图界面 + 真实 LocationTracker）+ 主清单（含定位权限）
     * - MAP_MODE=lite（未填 Key，或显式轻量化）：src/mapNone（空实现 + 无定位 LocationTracker）+ src/lite 清单（无定位权限）
     * 传入 -PMAP_MODE=... / -PAMAP_KEY=... 时 Gradle 会按新配置重新编译对应源码集。
     */
    sourceSets {
        getByName("main") {
            if (hasMap) {
                java.srcDir("src/mapFull/java")
            } else {
                manifest.srcFile("src/lite/AndroidManifest.xml")
                java.srcDir("src/mapNone/java")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
    }

    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.14"
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    // AMap 仅随「填写了地图 Key」的完整包打进 APK；无 Key 构建不包含该专有 SDK
    if (hasMap) {
        implementation("com.amap.api:3dmap:10.0.600")
    }
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.3")
    implementation("androidx.activity:activity-compose:1.9.0")

    implementation(platform("androidx.compose:compose-bom:2024.06.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation("androidx.navigation:navigation-compose:2.7.7")

    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")

    implementation("androidx.datastore:datastore-preferences:1.1.1")

    // Health Connect：升包后从系统健康 App 精确回溯「今天 0 点以来」已走步数
    // （系统健康 App 的今日步数即出自同一颗硬件计步器，读它即可把启动前的步数补进基线）
    // 用 alpha08：稳定版 1.1.0 要求 compileSdk 36 + AGP 8.9，本工程是 34 / 8.5.2 拉不动；
    // alpha09+ 要求 compileSdk 35，也只有 alpha05~alpha08 要求 34。alpha08 的 API
    // （getSdkStatus / getOrCreate / createRequestPermissionResultContract / readRecords）与稳定版一致。
    implementation("androidx.health.connect:connect-client:1.1.0-alpha08")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.3")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    /*
     * 液态玻璃底栏的「真·背景模糊」。
     *
     * 为什么是 0.7.3 而不是最新的 2.x：Haze 1.0+ 依赖 Compose UI 1.7，
     * 而 1.7 的插件产物是 Kotlin 2.0 的元数据，接进来就得把整个工程从
     * Kotlin 1.9.24 / compose-compiler 1.5.14 迁到 Kotlin 2.0 + compose plugin。
     * 0.7.3 是对着 Compose UI 1.6.7 编的，和本工程的 BOM 2024.06.00（1.6.8）同代，
     * 直接可用。以后真要升 Compose 1.7 再一起把 Haze 提到 1.x。
     */
    implementation("dev.chrisbanes.haze:haze:0.7.3")

    testImplementation("junit:junit:4.13.2")
}
