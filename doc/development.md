[English](development.en.md)

# ZeroTermux‑Next 开发文档

## 本地构建

- JDK 17，Android SDK Platform 37.1 和 Build Tools 36.0.0。
- Android 应用的最低版本是 API 26。UI 使用 Kotlin、Jetpack Compose 和 Material 3。
- Android Studio 可以直接打开项目根目录。命令行可设定 `JAVA_HOME` 与 `ANDROID_HOME`，或通过本机 `local.properties` 指定 SDK 路径。
- 运行核心用的原生库由 `tools/upstream.py prepare` 按 `upstream/` 里的登记文件生成：Termux 官方软件源的固定版本软件包下载校验后解包、改写依赖名，chroot-ng（只 arm64）与 ruri 两个 git-source 运行引擎从登记的固定提交源码交叉编译，产物写入 `app/src/main/jniLibs/`（生成物不入库）。需要 Python 3、网络和 Android NDK；NDK 版本由 `app/build.gradle.kts` 的 `ndkVersion` 统一固定，`prepare` 仅识别 `$ANDROID_HOME/ndk/` 下的该版本，缺了会报错写明安装方法；chroot-ng 走上游 Makefile，还需要本机有 make，ruri 用 NDK clang 直接编译。没有 NDK 时 prepare 生成其余产物后单独报错缺 NDK 的上游。下载的包缓存在 `build/upstream-cache/`，重复运行不再联网。上游的来源、版本、许可证和同步方法见 [doc/upstreams.md](upstreams.md)。
- 下载站地址与清单验签公钥不在仓库里。需要真实下载时，用 Gradle 属性 `downloadSitePrimary`、`downloadSiteMirror`、`catalogPublicKey`（例如写在用户目录的 `~/.gradle/gradle.properties`）或环境变量 `ZT_DOWNLOAD_SITE_PRIMARY`、`ZT_DOWNLOAD_SITE_MIRROR`、`ZT_CATALOG_PUBLIC_KEY` 提供；不提供地址时构建照常完成，只是没有下载站，配了地址没配公钥时构建失败并报出缺的属性。
- 应用自带的原生代码在 `app/src/main/cpp`（本地伪终端 `libztpty.so`），由 `externalNativeBuild` 用 CMake 编译，只生成 arm64-v8a 一个 ABI；需要在 SDK 里安装 CMake 组件（`sdkmanager "cmake;3.22.1"`）。这里的 NDK 与 `prepare` 用同一个版本，都由 `app/build.gradle.kts` 的 `ndkVersion` 固定。
- 远程访问网页的源码在 `tools/remote-web/`，打包后的静态产物已提交在 `app/src/main/assets/remote/`，Gradle 构建不调用 Node。修改网页源码后，在 `tools/remote-web/` 目录运行 `npm install && npm run build`（esbuild）重新生成产物；本地无手机服务端时用 `npm run dev` 生成带模拟数据的预览版并在本机打开。

```bash
python3 tools/upstream.py prepare
./gradlew :app:checkArchitecture :app:checkDocs :app:testDebugUnitTest :app:assembleDebug :app:lintDebug :app:checkNativeAlignment
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell am start -n dev.zerotermux/.MainActivity
```

| 构建类型 | 用途 |
| --- | --- |
| `debug` | 日常开发与界面验证，设置中有「调试工具」 |
| `release` | 正式发布：R8 压缩混淆并裁剪资源，不含调试工具；没有签名配置，`assembleRelease` 产出未签名包 |

`checkMinifiedMapping` 在 release 的 R8 mapping 上核对不能改名的条目：JNI 入口（`PtyProcess` 的 native 方法、termlib 的 `TerminalNative`）和 JCA 按名字实例化的 Ed25519 类，混淆后应用无法启动或验签失败，它随 `check` 一并运行，CI 也单独执行。CI（`.github/workflows/android.yml`）在上面的检查之外构建 `assembleRelease`（未签名）做冒烟，产物不上传。

## 代码结构

源码按功能分包，每个包放什么、各部分如何配合、不能破坏的约束，见[架构文档](ARCHITECTURE.md)。

## 验证方法

- 首次打开显示首次使用卡片。环境、终端、SSH、插件、运行配置和 AI 助手全部使用真实数据：环境列表来自本机记录，「启动」驱动真实的会话进程，运行中状态、内存与 CPU 从 /proc 采样，存储空间是环境目录的实际大小，删除会移除其文件：chroot 环境先经 `ruri -U` 卸载，/proc/mounts 里还有挂载点就拒绝删除。
- 「打开终端」建立新会话，「继续」回到最近的会话。终端是真实的 pty：命令真实执行，`clear`、Ctrl+L 和「重置终端」清屏。关闭仍在运行程序的会话前会确认。
- 添加的 SSH 主机是真实连接：经 cbssh 完成握手与登录，先由人核对主机密钥的指纹（与已保存的指纹不一致时会明确提示），再按所选方式登录：密码直接输入，密钥经 `SshKeyStore` 解锁后签名，连接成功后读一次 `/etc/os-release` 供主机图标识别发行版。认证对话框由 `ssh/data/SshConnectFlow` 的事件驱动：每一步（主机密钥确认、密码、口令、键盘交互问答、失败原因）由后端上报，界面只负责回答。会话由 `ssh/data/SshSessionHost` 托管，断线后按递增间隔自动重连（用上次登录的凭据静默完成），重连时 `SshSessionTransport` 换入新通道、屏幕保留；重试用完或手动停止后停在“已断开”，由人决定重连或关闭。
- 运行方式的检查在 `environment/data/RuntimeProbe`：chroot 先执行 `su -c id` 确认获取 root 权限，chroot-ng 运行打包的 `libchrootng.so --probe`（要求内核、seccomp 过滤器可用且允许 execmem），结果在进程内缓存；rootfs 环境还会核对目标环境架构：chroot-ng 仅支持 AArch64，chroot 运行本机架构，不符时报“环境不支持”。
- 环境的后端只有真实实现 `environment/data/RealEnvironmentBackend`（进程级单例 `EnvironmentListing`）。
- SSH 密钥的公钥来自真实的 ECDSA P-384、Ed25519 与 RSA-4096 密钥对，私钥经 Android Keystore 加密存储；生成默认 ECDSA P-384（secp384r1，SHA384withECDSA，签名转 SSH 的 mpint 格式），与 OpenSSH 新版 ssh-keygen 的默认一致，P-256、P-521 等其他曲线的 ECDSA 密钥导入时按不支持的曲线单独拒绝。「生成」与「导入」都产出真实密钥，导入解码 OpenSSH 或 PEM 私钥（PKCS#1、SEC1、PKCS#8，含加密文件，加密文件会重问口令），不支持的类型与无法读取的文件会说明原因。指纹按公钥计算。
- 同步已接入真实实现：`sync/data/SyncService` 驱动同步引擎，应用配置写 `config.json`，SSH 私钥加密写 `keys.ztenc`，WebDAV、Workers、SFTP 三种传输与冲突规则见 runtime.md「应用同步」。Workers 的 API 令牌与 WebDAV 密码经 Android Keystore 封存，界面只显示是否已设置。
- 环境的导入导出是真实实现：导出由 `environment/data/EnvironmentExporter` 在运行引擎里执行环境自带的 `tar` 完成，本地导入由 `environment/data/BackupProbe` 一遍扫描识别来源、`BackupImports` 与 `RootfsInstaller` 分别完成 Termux 备份与发行版包的导入；格式与取舍见 runtime.md「备份的导入与导出」。
- 环境记录用本地稳定 ID 区分；运行状态和终端会话在进程重开后重置。
- AI 助手发出真实请求。`ai/data/RealAi` 是正式后端：`ai/data/AiHttp` 只负责 HTTP 传输（JDK HttpURLConnection，无第三方网络库），`ai/data/AiApi` 组装 OpenAI Chat Completions 与 Anthropic Messages 两种格式的请求并解析应答、把 HTTP 状态和服务商错误体映射为 `AiFailure` 种类，`RealAi` 组装系统提示词和用户消息（任务、可选的环境信息、每步命令与输出，含截断规则，见 design.md）。API 密钥由 `ai/data/AiKeyStore` 用 Android Keystore 封存。连接测试和模型列表走同一套请求。单元测试在 `app/src/test/.../ai/data/`：`AiApiTest` 测请求组装与应答解析，`RealAiTest` 用本机 HttpServer 假服务端走 check/models/next 全流程，`AiKeyStoreTest` 用内存存储与伪封装器测密钥读写。
- 长按图标的入口指向未导出的 `.app.ShortcutActivity`，需要 root 后用 adb 触发（先 `adb root`，或通过 `su 0`），例如 `adb shell su 0 am start -a dev.zerotermux.action.REPAIR -n dev.zerotermux/.app.ShortcutActivity`，其余动作是 `CONTINUE`、`NEW_SESSION`、`SSH`、`PLUGINS`。
- 测试与 CI 都有超时兜底：`Test` 任务设整体超时，测试里启动子进程的辅助函数统一带超时（等待有上限，超时销毁进程并让测试失败），CI job 也设 `timeout-minutes`。挂住的检查按超时失败，不会无限等待：2026-12-14 一个单元测试等子进程结束等了 3 个多小时，期间所有排队的 CI 都被堵住。

界面上每种状态都能在模拟器或真机上真实复现，不依赖任何模拟数据。下表按状态列出复现方法；标“需要特定设备”的状态在不满足条件的机器上天然出现，无法在一台满足全部条件的设备上人为触发。

| 状态 | 复现方法 |
| --- | --- |
| 创建/编辑环境时 chroot-ng 置灰“设备不支持”，启动时报同一原因 | 需要不满足条件的设备：应用只给 arm64 打包 `libchrootng.so`，32 位设备没有它；arm64 设备上 `libchrootng.so --probe` 因内核、seccomp 或 execmem 不满足而失败时同样出现。在满足条件的设备上无法人为触发。 |
| chroot-ng 置灰“环境不支持” | 让环境 rootfs 的架构读不出或不是 AArch64：装好 PRoot/chroot-ng 环境后删掉 `environments/<id>/rootfs` 下全部候选二进制（`bin/sh`、`usr/bin/env` 等），或换入一个 32 位发行版的文件。 |
| chroot 各 root 状态（需要 root、在管理器中授权、被拒绝、请求失败） | 由设备真实状态决定：无 root 设备显示需要 root；装了 Magisk/KernelSU 但没授权显示“在 XX 中授权”；授权后在弹窗里拒绝显示被拒绝。在有 Magisk 的模拟器上撤销或授予本应用授权即可逐个看到。 |
| chroot 置灰“设备不支持” | 需要不满足条件的设备：应用只给 arm64 打包 `libruri.so`。 |
| chroot 置灰“环境不支持” | 同 chroot-ng 的环境不支持：rootfs 架构不是 AArch64 或读不出。 |
| 环境启动失败（含“运行核心未响应”） | 破坏环境文件后启动：删掉 rootfs 的 `bin/sh`，或 Termux 环境在基础包装完前启动。失败原因按实际失败分类显示；没有分类信息时显示“运行核心未响应”。 |
| 下载中断 | 下载进行中断网：`adb shell svc wifi disable` 加 `svc data disable`（或开飞行模式），下载失败并可重试；恢复网络后重新下载。 |
| 同步页显示上次运行失败并给出报告入口 | 把同步目标指向不可达地址或错误凭据（如 SFTP 指向 `10.255.255.1` 或故意写错口令）跑一次同步。 |
| 环境列表显示“记录无法读取” | debug 包可用 `run-as dev.zerotermux` 把 `shared_prefs/environments.xml` 写坏（截断或非法 XML）后重启应用。 |
| 保存默认 shell 失败 | chroot 环境属主还原后 rootfs 归 root：在访客里经 `su` 给 `etc/passwd` 加不可变位（`chattr +i`）或改只读，再在设置里保存默认 shell。 |
| AI 回答无法读取、AI 不报告上下文上限 | 用本地假服务端（参考 `tools/` 下 AI 联调用的假 OpenAI 服务端写法）返回畸形应答或缺少 usage/context 字段的应答，把 AI 连接地址指向它。 |
| SSH 主机密钥改变警告 | 连过一次后让 sshd 换主机密钥：删掉 sshd 的 `ssh_host_*` 密钥并重启 sshd，再连接同一主机。 |
| SSH 键盘交互问答 | sshd 配置开 `KbdInteractiveAuthentication yes` 后连接，认证走问答步骤。 |
| SSH 连接断开与自动重连 | 建立连接后 `svc wifi disable` 断网：终端显示断开并按递增间隔重连；恢复网络后自动回来，也可手动重连或关闭。 |
| 密码或密钥口令错误 | 连接时故意输错密码，或用带口令密钥时输错口令：输入框下说明原因并清空，可重输；不给出口令则跳过这把密钥试下一把。 |
| 插件已安装、已停用 | 从市场安装插件或导入 `.ztplugin`；在插件详情里停用。 |
| 插件“有更新” | 需要清单里某插件的版本高于本机已装版本：装旧版 `.ztplugin` 后等市场上架新版，或手里有旧版安装包先装。单机无法稳定复现。 |
| 环境运行中、多个会话、已停止、改过名 | 创建环境并启动，开多个终端会话；停止环境、重命名都是普通操作。 |
| SSH 主机从未连接、已断开 | 新建主机不连接即是“从未连接”；连接后停掉 sshd 或断网即是“已断开”。 |
| SSH 密钥带口令 | 生成或导入密钥时设置口令。 |
| 运行配置 | 创建环境页真实创建并在编辑里保存。 |
| MCP 或远程访问“没有可用的网络” | 打开开关后关掉 Wi-Fi 与热点（`adb shell svc wifi disable`）；连回 Wi-Fi 后自动启动、地址出现。 |
| MCP 或远程访问“端口被占用” | 先让别的进程占住端口再打开开关，例如在 Termux 环境里运行 `nc -l -p 8443`（远程访问）或 `nc -l -p 8080`（MCP）。 |
| 远程访问“证书无法使用” | 删掉 Keystore 里的证书密钥后重开：debug 包里清除应用数据中的 `remote_access` 偏好的证书项，或换一台没有该密钥的设备恢复同一份配置。 |
| 配对码过期、重新生成 | 打开“配对新设备”后等 5 分钟；或点“重新生成”，旧码在浏览器里会显示不可用。 |
| 在线客户端数 | 用 `curl -H "Authorization: Bearer <令牌>" http://<地址>:8080/mcp/<服务>` 发一个 keep-alive 请求，设置首页 MCP 行显示“1 个客户端在线”。 |
| 空状态（无环境、无主机、无插件、无密钥） | 全新安装或清空数据后各列表天然为空。 |

以下状态随模拟数据整体删除，不再有对应界面：示例环境与会话、示例 SSH 主机与示例密钥、示例插件安装状态、示例运行配置、示例权限模板与 MCP 服务、示例 AI 应答，以及安全密钥的全部界面（注册、PIN、触碰等待）。`access` 与 `remote` 的外部访问功能尚无界面，模板与服务的示例没有界面状态可言，接入界面时再按真实数据补验证。

## 本地化

可翻译文案的英文源在 `res/values/strings.xml`，简体中文在 `res/values-zh/strings.xml`；法语、印尼语、日语、韩语由 `translations/<语言>.csv` 译表经 `python3 tools/i18n.py import` 生成到 `res/values-*`，生成文件不手改，`python3 tools/i18n.py check` 校验一致。应用内语言设置（`settings` 的 `AppLanguage`）可覆盖系统语言：跟随系统 / 简体中文 / English / Français / Bahasa Indonesia / 日本語 / 한국어；系统语言不在其中时回退到英语。品牌与发行版名称、通用元数据格式只在默认资源声明一次。新增英文文案要同时更新中文并保持格式参数一致，译表里对应行由 `export` 标为待复核。中文的复数资源只写 `other`。

## 素材来源

Debian Open Use Logo © 1999 Software in the Public Interest, Inc.。项目使用 CC BY‑SA 3.0 授权，将 SVG 转成 Android VectorDrawable。Ubuntu Circle of Friends 来自 Canonical，用于辨认对应发行版。资源文件注明了官方素材地址。[Debian 素材与许可证](https://www.debian.org/logos/) · [CC BY‑SA 3.0](https://creativecommons.org/licenses/by-sa/3.0/) · [Canonical 的 Ubuntu 标志说明](https://canonical.com/blog/a-new-look-for-the-circle-of-friends)

界面图标中的扳手、钥匙、USB 与外部链接图标取自 [Material Symbols](https://github.com/google/material-design-icons)（Apache-2.0）。应用图标是本项目原创，源文件在 `doc/icon/zerotermux-next-icon.svg`。
