# Android 原生接入

AlignApps 归因 SDK 的 Android 原生接入，按 1、2、3 接入即可，代码可直接复制。

SDK 版本：`0.2.2`

## 1. 添加依赖

使用 SDK 的 AAR（版本 0.2.2）：

- 下载：[android/libs/alignapps-sdk-0.2.2.aar](android/libs/alignapps-sdk-0.2.2.aar)
- SHA-256：`0563587a34b9d1a5c0e54a555ebb386d7cfa36468fc0e26243742f9195483405`
- 放到你 App 的 `app/libs/alignapps-sdk-0.2.2.aar`

`app/build.gradle.kts`：

```kotlin
repositories {
    google()
    mavenCentral()
}

dependencies {
    implementation(files("libs/alignapps-sdk-0.2.2.aar"))
    // AAR 不包含以下传递依赖，必须一起加：
    implementation("org.jetbrains.kotlin:kotlin-stdlib:2.2.21")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.android.installreferrer:installreferrer:2.2")
    implementation("com.google.android.gms:play-services-ads-identifier:18.1.0")
    implementation("com.google.android.gms:play-services-appset:16.1.0")
}
```

说明：
- 如果 Gradle 不识别 `files(...)` 形式的 AAR，改用 flatDir：
  ```kotlin
  repositories { flatDir { dirs("libs") } }
  dependencies { implementation(name = "alignapps-sdk-0.2.2", ext = "aar") }
  ```

## 2. 初始化

在 `Application.onCreate()` 初始化（`appKey` / `serverUrl` 建议用 `buildConfigField` 注入，不要硬编码）：

```kotlin
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        AlignApps.initialize(
            this,
            AlignAppsConfig(
                appKey = BuildConfig.ALIGNAPPS_APP_KEY,
                serverUrl = BuildConfig.ALIGNAPPS_SERVER_URL
            )
        )
    }
}
```

`build.gradle.kts`：

```kotlin
android {
    buildFeatures { buildConfig = true }
    defaultConfig {
        buildConfigField("String", "ALIGNAPPS_APP_KEY", "\"YOUR_APP_KEY\"")
        buildConfigField("String", "ALIGNAPPS_SERVER_URL", "\"https://attribution.example.com\"")
    }
}
```

初始化不会阻塞；`install` / `open` 事件在后台自动上报。

## 3. 把 installId 交给业务服务端

```kotlin
val installId = AlignApps.getInstallId()
// 登录/注册后把 installId 交给你的服务端，服务端上报 register / purchase 时带上 install_id
```

客户端不需要手动上报 install。

## Java 版接入

如果你使用 Java 开发（Gradle 使用 Groovy 脚本），按下面方式接入，和 Kotlin 版功能一致。

`app/build.gradle`：

```groovy
android {
    buildFeatures { buildConfig true }
    defaultConfig {
        buildConfigField "String", "ALIGNAPPS_APP_KEY", "\"YOUR_APP_KEY\""
        buildConfigField "String", "ALIGNAPPS_SERVER_URL", "\"https://attribution.example.com\""
    }
}

dependencies {
    implementation files("libs/alignapps-sdk-0.2.2.aar")
    // AAR 不包含以下传递依赖，必须一起加：
    implementation "org.jetbrains.kotlin:kotlin-stdlib:2.2.21"
    implementation "org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0"
    implementation "com.squareup.okhttp3:okhttp:4.12.0"
    implementation "com.android.installreferrer:installreferrer:2.2"
    implementation "com.google.android.gms:play-services-ads-identifier:18.1.0"
    implementation "com.google.android.gms:play-services-appset:16.1.0"
}
```

在 `Application.onCreate()` 初始化（和 Kotlin 一样，只传 `appKey` / `serverUrl` 即可，其余参数使用默认值）：

```java
package com.example.app;

import android.app.Application;
import com.alignapps.sdk.AlignApps;
import com.alignapps.sdk.AlignAppsConfig;

public class App extends Application {
    @Override
    public void onCreate() {
        super.onCreate();
        AlignAppsConfig config = new AlignAppsConfig(
                BuildConfig.ALIGNAPPS_APP_KEY,
                BuildConfig.ALIGNAPPS_SERVER_URL
        );
        AlignApps.initialize(this, config);
    }
}
```

把 installId 交给业务服务端：

```java
String installId = AlignApps.getInstallId();
// 登录/注册后把 installId 交给你的服务端，服务端上报 register / purchase 时带上 install_id
```

客户端不需要手动上报 install，`install` / `open` 事件会在后台自动上报。
