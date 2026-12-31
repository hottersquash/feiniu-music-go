# 编译和打包

Android Studio 或命令行均可。安装 JDK 17、Android SDK Platform 35 和 Build Tools 35.0.0，设置 `ANDROID_HOME` 或在本机的 `local.properties` 填写 `sdk.dir`。仓库已包含 Gradle Wrapper。以下命令在仓库根目录运行，Windows 把 `./gradlew` 换成 `.\gradlew.bat`。

## 开发和验证

```bash
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:assembleRelease
python3 -m unittest discover -s ci
bash tests/update-server.sh
```

Python 测试需要 3.11 以上。缓存集成测试需要 Linux、Bash、jq、flock 和 GNU coreutils，使用模拟发行版，不访问网络。Android 输出目录为 `app/build/outputs/apk/`。

| 用途 | 文件 |
| --- | --- |
| 设备调试 | `debug/app-debug.apk` |
| 供隔离签名任务使用 | `release/app-release-unsigned.apk` |
| 明确选择本地签名 | `release/app-release.apk` |

普通构建不会打开 `keystore.properties`。如需在可信机器上用自己的证书签名，在项目根目录创建该文件，填写 `storeFile`、`storePassword`、`keyAlias` 和 `keyPassword`，再运行 `./gradlew -PsignLocally=true :app:assembleRelease`。不要把签名文件和口令提交到 Git 或发到聊天中。保留独立的离线备份。

## 自建更新服务

包名为 `dev.feiniumusicgo`。必须使用原证书才能覆盖安装。设置页会检查已安装应用的签名证书，第三方签名及 Debug 默认无法使用官方源。要自建服务，请同时设置以下 Gradle 属性，可放在私有的用户级 `gradle.properties`。

- `updateOrigin` 填裸 HTTPS 源站，不带路径。客户端会追加 `/updates/feiniu-music-go/latest.json`。设为空字符串可关闭更新。
- `updateCertSha256` 填自己签名证书的 64 位十六进制 SHA-256 指纹，可用 `apksigner verify --print-certs` 查看。请勿填写私钥。

APK 中包含飞牛 Web 协议使用的固定签名常量，相关公开资料见 [FN Connect](https://github.com/seasonyuu/FnMusic/blob/a5758c395ef89df28e8c9bf9bb98476d7161f536/api.md#L173) 和 [飞牛音乐](https://github.com/seasonyuu/FnMusic/blob/a5758c395ef89df28e8c9bf9bb98476d7161f536/api.md#L257)。个人 NAS 账号、会话凭据与 APK 发布签名密钥需单独保护。

直接依赖包括 [AndroidX Core 与 Media3](https://developer.android.com/jetpack/androidx)、[Kotlin 协程](https://github.com/Kotlin/kotlinx.coroutines)、[OkHttp](https://github.com/square/okhttp)、[Guava](https://github.com/google/guava) 和 [Gson](https://github.com/google/gson)。开发工具包括 [Gradle Wrapper](https://github.com/gradle/gradle) 和 [JUnit 4](https://github.com/junit-team/junit4)。请保留各依赖的许可和声明。
