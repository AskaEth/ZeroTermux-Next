[English](remote-access.en.md)

# 远程网页访问接口

本文是远程网页访问对外接口的规格：浏览器经 HTTPS 连到手机上的 ZeroTermux‑Next，完成一次配对后按权限使用环境与终端。实现分两半：`remote/` 包是与传输无关的核心（配对、证书、请求处理器），HTTP/HTTPS 与 WebSocket 的收发由服务端单独实现；网页按本文实现。

远程访问只有一条入口：HTTPS。证书由手机上的设置页管理——自动生成（Android Keystore 里不可导出的密钥加自签名证书）或上传（PEM 链加私钥、PKCS#12）。网页不提供删除环境、导出备份、修改设置的接口，这些操作只在手机上进行。

## 认证

配对成功后浏览器持有一枚随机凭据（256 位，base64url），服务端只存它的 SHA-256 摘要。凭据两种送法，任选：

- Cookie `zt_remote`：`Path=/; HttpOnly; Secure; SameSite=Strict`，配对接口签发，会话级。
- 请求头 `Authorization: Bearer <credential>`：给不带 Cookie 的客户端。

凭据缺失或不认识时，除配对页与配对接口外的所有请求都返回 `401`。每个已认证请求都会刷新该浏览器的“最近访问”时间。

## 配对

手机发起配对得到 6 位数字配对码，5 分钟有效：一码只能用一次，重新生成作废旧码，连续 5 次输错作废当前码。流程：

1. 浏览器打开 `https://<手机地址>:<端口>/`，得到配对页（纯 HTML+JS，无外部资源）。已配对的浏览器在这一页显示“已配对”与环境列表入口。
2. 用户在手机上打开配对界面，输入浏览器提交的配对码。
3. 浏览器 `POST /api/pairing` 提交配对码，成功后拿到凭据（响应体与 `Set-Cookie` 各一份，凭据只出现这一次）。

配对码错误、过期、不可用、已配对的应答：

| 情形 | HTTP | `error.kind` |
| --- | --- | --- |
| 配对码不对（尚有次数） | 400 | `pairing.wrong_code`，附 `attemptsLeft` |
| 配对码已过 5 分钟 | 400 | `pairing.expired` |
| 没有可用配对码（未生成、已用、被锁、已取消） | 400 | `pairing.unavailable` |
| 浏览器已持有有效凭据又来配对 | 409 | `pairing.already_paired` |

配对成功的响应体：

```json
{"credential": "...", "browser": {"id": "...", "name": "Chrome on Android", "pairedAt": 1760000000000, "lastAccessAt": null}}
```

`browser.name` 由 User-Agent 归纳（浏览器与系统，如 “Chrome on Android”），不回显原始 UA。

## 权限

每个接口按远程访问条目当前的权限判定（与 MCP 服务同一套 `access` 模型：功能区档位加对象范围，支持“完全访问”）。判定在每次请求时解析权限模板，模板改动即时生效；引用的模板被删掉时所有接口拒绝。未配对请求只能访问配对页与配对接口。列表接口按对象范围逐条过滤；作用于单个对象的接口在对象不在范围内时返回 `403` 而不是 `404`，不泄露对象是否存在。

| 接口 | 功能区 | 档位 | 对象范围 |
| --- | --- | --- | --- |
| `GET /api/environments`、`GET /api/environments/{id}` | Environments | ReadOnly | 环境 |
| `POST /api/environments/{id}/start`、`/stop` | Environments | Operate | 环境 |
| `GET /api/sessions`、`GET /api/sessions/{id}` | Sessions | ReadOnly | 会话所属环境 |
| `POST /api/sessions` | Sessions | Operate | 目标环境 |
| `WS /api/terminal/{sessionId}` | Sessions | Operate | 会话所属环境 |

## REST 接口

应答均为 `application/json; charset=utf-8`。出错统一为：

```json
{"error": {"kind": "<错误类别>", ...}}
```

`error.kind` 取值：`auth.required`（401）、`permission.denied`（403）、`not_found`（404）、`method.not_allowed`（405）、`request.malformed`（400，请求体不是接口要求的 JSON 形状）、`pairing.*`（见上表）、`environment.not_running`（409，环境不能开会话：未运行或文件未装完）、`session.unavailable`（503，会话或其环境在附加前消失）、`internal_error`（500，服务器内部或静态资源读取失败）。路径参数不是数字按 `not_found` 处理。

### `GET /api/environments`

环境列表，按权限范围过滤。应答 `{"environments": [<环境对象>, ...]}`。

环境对象字段：

| 字段 | 类型 | 含义 |
| --- | --- | --- |
| `id` | number | 环境 id |
| `name` | string | 显示名（自定义名，否则发行版名） |
| `distribution` | string | 发行版，如 `Debian` |
| `runtime` | string | 运行方式，如 `PRoot` |
| `status` | string | `Running`、`Stopped`、`Ready`、`Starting`、`Failed` |
| `storage` | string | 已用存储，预格式化，如 `12.4 GB` |
| `startedAt` | number\|null | 最近一次启动时间（epoch 毫秒） |
| `lastUsedAt` | number\|null | 最近一次终端活动时间 |
| `failure` | string\|null | 失败类别：`RuntimeCheck`、`InstallNoNetwork`、`InstallDownload`、`InstallVerify`、`InstallSpace`、`InstallFiles`、`PluginUnavailable`、`PluginScript`、`Storage`、`DeleteSessions`、`DeleteMounts`、`DeleteFiles` |
| `install` | object\|null | 文件安装进度 `{"state": "Installing"\|"Interrupted"\|"Failed", "phase": "download"\|"unpack"\|"setup"\|null}`；无安装或已完成为 null |
| `filesReady` | boolean | 环境文件是否已在设备上——为 false 时启动不会成功，网页应禁用启动按钮 |

### `GET /api/environments/{id}`

单个环境，字段同上；不存在为 `404`。

### `POST /api/environments/{id}/start`、`POST /api/environments/{id}/stop`

启动或停止环境（停止同时结束其会话）。应答 `200` 加环境对象（启动是异步的，返回时状态可能仍是 `Starting`）；环境不存在为 `404`。

### `GET /api/sessions`

终端会话列表，按权限范围过滤。应答 `{"sessions": [<会话对象>, ...]}`。

会话对象字段：

| 字段 | 类型 | 含义 |
| --- | --- | --- |
| `id` | number | 会话 id |
| `environmentId` | number | 所属环境 |
| `number` | number | 会话序号 |
| `directory` | string | 工作目录 |
| `title` | string\|null | 会话标题 |
| `lastCommand` | string\|null | 最近一条命令 |
| `lastActiveAt` | number | 最近活动时间 |
| `runningProgram` | string\|null | 前台仍在运行的程序，如编辑器或服务 |
| `exitCode` | number\|null | 进程退出码；运行中为 null |

### `POST /api/sessions`

打开终端会话。请求体 `{"environmentId": <id>, "new": <bool>}`：`new` 缺省为 false，取环境当前会话（没有就建一个）；`new: true` 总是新建。应答 `200 {"session": <会话对象>}`；环境不能开会话为 `409 environment.not_running`，环境不存在为 `404`。

### `GET /api/sessions/{id}`

单个会话，字段同上；不存在为 `404`。

### `WS /api/terminal/{sessionId}`

WebSocket 升级打开终端。握手要求 `Origin` 等于 `https://{Host}`（与页面同源，含端口），不符返回 `403`；随后完成认证与权限判定：未认证 `401`、无权限 `403`、会话不存在 `404`、后端不能附加 `503 session.unavailable`。升级成功后进入下节的消息协议。

## WebSocket 终端协议

`/api/terminal/{sessionId}` 升级为 WebSocket 后：

- **服务端 → 客户端，二进制帧**：终端输出原始字节。连接建立后先发快照——能让一个全新 xterm 兼容终端还原当前屏幕（含光标、颜色、模式与回看历史）的字节序列——再无缝接实时输出；快照与实时输出之间不重复不遗漏。二进制帧可任意分片，接收方按到达顺序拼接。
- **服务端 → 客户端，文本帧（JSON）**：
  - `{"type":"attached","sessionId":<id>,"snapshotComplete":<bool>}`：快照二进制帧之后、实时输出之前发一次。`snapshotComplete` 为 false 表示快照从保留缓冲的中间开始，画面可能缺少更早的状态。
  - `{"type":"exit","status":<code>}`：程序退出，附带退出码。
  - `{"type":"end","reason":"session_ended"|"overflowed"}`：输出流结束。`overflowed` 表示该客户端消费太慢被断开缓冲，其余客户端不受影响。
- **客户端 → 服务端，文本帧（JSON）**：
  - `{"type":"input","data":"<base64>"}`：写给程序的字节。
  - `{"type":"resize","columns":<n>,"rows":<n>}`：终端尺寸（字符格；像素尺寸不适用网页）。当前只记录，尺寸协商策略后续单独定。
- **客户端 → 服务端，关闭帧**：断开观察者；缓冲输出排空后服务端发 `end`/`detached` 语义的结束。

所有写入经会话唯一的有序写入路径，与应用界面、AI 的输入互不交错。

## 传输限制

MCP 与远程访问两个监听共用同一套 HTTP 收发，限制一致：

- 认证在请求体读取之前依据请求头完成；未认证请求的请求体上限 64 KiB（配对请求足够），已认证请求 8 MiB，超出返回 `413`。
- 请求头与请求体共享 30 秒截止：拖延发送或逐字节发送都会在预算耗尽时断开连接。
- 每个来源地址最多同时 8 条连接，全局 64 条；超出在接受时直接关闭。

MCP 端点走明文 HTTP：同一 Wi-Fi 上能抓包的人可以读到访问令牌，而令牌就是该服务的全部权限。远程访问只走 HTTPS，不受此限。

## 证书与信任

自签名证书的浏览器会报证书警告；配对页提示用户核对手机上显示的 SHA-256 指纹（`CertificateMetadata.fingerprint`，冒号分隔大写十六进制）后继续。重新生成证书只换证书不清配对——已配对浏览器需要重新信任新指纹。上传证书按 PEM（证书链叶子在前 + PKCS#8/PKCS#1/EC 私钥）或 PKCS#12（带口令）导入，导入时校验私钥与证书匹配、证书在有效期内；私钥封存后不落明文。

## 网页

远程访问网页源码位于 `tools/remote-web/`，打包后的静态产物随应用分发于 `app/src/main/assets/remote/`，由 `remote/data/RemoteAssets.kt` 提供静态资源读取与路径安全校验（仅限 `assets/remote/` 内，`/` 映射到 `index.html`，`/api/` 不走静态资源）。

- **页面**：
  - **配对页**：未配对时输入手机端显示的 6 位配对码提交，同时轮询配对状态，配对成功后自动进入环境列表。
  - **环境列表**：显示名称、发行版、运行方式、状态、已用存储、安装阶段与失败原因；按权限控制启动与停止（`filesReady` 为 false 时不提供启动）。
  - **会话列表**：按环境分组展示目录、最近命令、运行中程序与活动时间，支持新建会话与打开网页终端。
  - **网页终端**：基于 xterm.js 5.5 与 `@xterm/addon-fit`，按上节 WebSocket 协议收发二进制输出与 JSON 控制帧，支持窗口变化自动 resize、退出/结束提示及断线重连。
  - **开源许可页**：在页脚标明界面样式来自 PurevEP / PureLXC / PureVM 项目，并提供 xterm.js（MIT）与 PureLXC 样式（MPL-2.0）许可证文本查看。
- **语言与外观**：随浏览器语言自动切换简体中文（`zh*`）和英语（其余），浅色与深色模式随系统自动切换；错误按 `error.kind` 映射为本地化文案，不显示错误码。
- **样式出处**：基础界面样式与主题变量复用自 PurevEP / PureLXC / PureVM 项目（MPL-2.0），终端使用 xterm.js（MIT）。
- **重新生成方法**：在 `tools/remote-web/` 目录执行 `npm install && npm run build`（使用 esbuild 打包），生成产物直接写入 `app/src/main/assets/remote/`。Gradle 构建本身不调用 Node。
