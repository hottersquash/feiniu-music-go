# 编译和打包

用 Android Studio 打开项目根目录，选 JDK 17，装好 Android SDK 35，等 Gradle 同步完成。

下面的命令在项目根目录运行。macOS 和 Linux 把 `.\gradlew.bat` 换成 `./gradlew`。

## 自己试用

```powershell
.\gradlew.bat :app:assembleDebug
```

编译好后，把 `app/build/outputs/apk/debug/app-debug.apk` 装到设备上就能用。

## 跑测试

```powershell
.\gradlew.bat :app:testDebugUnitTest :app:lintDebug
```

## 打正式包

把签名文件放在项目根目录，旁边建一个 `keystore.properties`。按自己的签名信息填写下面四项。

```properties
storeFile=feiniu-release.keystore
storePassword=签名库密码
keyAlias=密钥别名
keyPassword=密钥密码
```

```powershell
.\gradlew.bat :app:assembleRelease
```

签名后的安装包在 `app/build/outputs/apk/release/app-release.apk`。

应用包名是 `dev.feiniumusicgo`。以后要覆盖升级，包名和签名都得保持一致。签名文件和密码请单独备份，别提交到 Git。
