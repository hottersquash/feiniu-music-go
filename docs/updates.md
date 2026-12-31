# 正式发布与升级服务

[GitHub Releases](https://github.com/hottersquash/feiniu-music-go/releases) 保存正式包和 `update.json`。自有服务器每小时查询发行版，按数字版本号筛选，在本地缓存通过校验的 APK。客户端只请求[自有更新入口](https://fn-music.787877.xyz/updates/feiniu-music-go/latest.json)，并按清单的 `downloadUrl` 下载。替换上游时保持该接口即可。

## 正式发版

1. 在 `app/build.gradle.kts` 修改 `releaseVersion`。按 `主版本 × 10000 + 次版本 × 100 + 修订版本` 生成内部版本号，后两段均为 0 到 99。`0.1.0` 沿用历史内部版本号 1，首个带更新功能的 `0.1.1` 为 101。
2. 更新 `CHANGELOG.md`。每个版本只写一个 `## X.Y.Z` 小节，使用一行一条的 `- ` 列表。先合入 `main`，确认 [Android checks](https://github.com/hottersquash/feiniu-music-go/actions/workflows/check.yml) 通过。
3. 首次发布前确认 HTTPS 服务正常、已配置签名环境、正式密钥已有离线备份。维护者检查待发布提交后推送标签。

```bash
git fetch origin
git tag -a v0.1.1 -m "发布飞牛音乐 Go 0.1.1" origin/main
git push origin refs/tags/v0.1.1
```

只有仓库所有者推送新建、受保护的正式标签才能进入[发布流程](../.github/workflows/release.yml)。任务会验证提交归属、标签与包版本、历史版本、变更记录、JVM 测试、Lint、包名、最低 SDK 和证书。正式文件按最终签名 APK 计算摘要和字节数。两个附件先上传到草稿，核对齐全后才公开。已有同名草稿也会阻止重复发布。发布失败时检查运行日志与草稿，避免强推标签或覆盖已有附件。

### 隔离密钥

- 在仓库 Settings → Rules → Rulesets 中，保护 `refs/tags/v*` 的创建、更新和删除，只有管理员可绕过。不要将管理员权限授予普通贡献者。正式标签只能指向审核过的 `main` 提交，特别要检查工作流文件。
- 在 Settings → Environments → `android-release` 选择 Selected branches and tags，仅放行标签 `v*.*.*`。普通分支、PR 和 Fork 不应获得此环境的凭据。禁止把正式密码放入仓库级或组织级通用 Secrets。
- 在隔离环境中先用无价值的测试凭据验证分支、修改工作流的 PR、Fork 和非授权执行都拿不到签名材料。验证前保持正式凭据为空。环境的标签限制只判断引用名称，维护者仍须审核标签提交。
- 验证完成后在该环境的 Environment secrets 下分别加入 `ANDROID_KEYSTORE_BASE64`、`ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_ALIAS`、`ANDROID_KEY_PASSWORD`。第一项是原签名库的 Base64 编码，其余分别为库密码、别名与私钥密码。不要在命令日志里输出这些值。
- 签名任务使用新运行器，不检出仓库、不运行 Gradle，仅在签名步骤使用密钥，校验证书并清除临时文件。发布任务单独获得写入 Release 的权限。自有更新服务器不接触签名库与 GitHub 令牌。

参考 [GitHub 部署环境](https://docs.github.com/en/actions/reference/workflows-and-actions/deployments-and-environments) 与 [GitHub Releases API](https://docs.github.com/en/rest/releases/releases)。

## 服务器

部署目录为 `/home/byan/feiniu-music-go`。普通用户安装 `update.sh`、`releases.jq`、`nginx/update.conf` 和 `install-nginx.sh`，第一次从 `config.example.json` 复制 `config.json`。后续部署保留实际配置和缓存。依赖 Linux、Bash、curl、jq 1.6 以上、flock、GNU coreutils、cron 和 Nginx。也可将校验过的 jq 放入部署目录的 `bin/`。

```bash
cd /home/byan/feiniu-music-go
chmod 700 update.sh
chmod 600 config.json
./update.sh refresh
cat public/latest.json
```

普通用户的 crontab 中保留一条整点任务。

```cron
0 * * * * /home/byan/feiniu-music-go/update.sh refresh >> /home/byan/feiniu-music-go/logs/refresh.log 2>&1
```

域名 `fn-music.787877.xyz` 解析到主机且 80 和 443 可访问后，在服务器上审阅脚本和站点配置，再执行下列命令。适用于本项目 Debian 系列主机，需要 sudo。首次运行可能要求确认安装 Certbot、输入证书联系人或接受证书服务条款。

```bash
sudo bash /home/byan/feiniu-music-go/install-nginx.sh
curl -fsS https://fn-music.787877.xyz/updates/feiniu-music-go/latest.json
```

脚本只管理独立的 `fn-music.787877.xyz.conf`。HTTP 用于域名验证和 HTTPS 跳转。TLS 站点只公开清单和指定格式的当前 APK，配置、缓存和日志保留在公开目录之外。应用安装需要用户主动操作并由 Android 确认。

## 缓存、撤回和恢复

- 匿名分页读取正式 Releases，按版本号降序过滤草稿、预发布、重复、缺附件和非法标签。只允许同一仓库和标签下的 `update.json` 与 `FeiniuMusicGo-X.Y.Z.apk`。
- 已缓存版本对照附件 ID、大小和本地 SHA-256，版本未变时不重新下载清单或 APK。相同版本更换附件会报错。新版本先校验元数据，再下载到私有临时目录，验证大小、SHA-256 以及 GitHub 提供的摘要，成功才原子切换。缓存文件通过硬链接公开，无需复制第二份。
- 本地保留曾成功下载的版本供撤回时回退。请监控 `cache/` 和 `logs/` 的磁盘用量。若本地包损坏，先暂停分发，核对版本和附件后将受损包及对应 `cache/内部版本号.json` 移到隔离目录，刷新并核验后再恢复。
- 上游请求失败不延长有效期。`lastSuccessAt` 与 `expiresAt` 是 UTC 秒级时间戳，最长有效 24 小时。过期时客户端拒绝升级，即使 cron 已停也生效。
- `enabled=false` 表示暂停。`versionCode=null` 表示没有可推荐包，这两种情况都不返回下载链接。`blockedVersions` 保存撤回的内部版本号。用户已装撤回版本时会收到提示，不自动降级。
- 有新版时还包含 `versionName`、`minSdk`、`fileName`、`fileSize`（字节）、`sha256`、`releaseDate`、`changelog`（字符串数组）和 `downloadUrl`。下载前由用户确认，下载后客户端核对文件、包名、签名及版本。
- 离线控制命令立即更新公开清单，同时移除不再分发的本地下载入口。已下载的副本和 GitHub 原始附件仍可能可用。彻底下架时还需处理 GitHub 上的发行版。

| 命令 | 用途 |
| --- | --- |
| `./update.sh refresh` | 立即刷新，遇到并发刷新则退出 |
| `./update.sh block 102` | 撤回内部版本号 102，优先回退到缓存中可用的版本 |
| `./update.sh unblock 102` | 解除撤回 |
| `./update.sh disable` | 暂停分发 |
| `./update.sh enable` | 恢复分发，保留撤回记录 |
