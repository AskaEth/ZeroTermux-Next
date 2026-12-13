// UI strings for the remote web pages. The page follows the browser language:
// Simplified Chinese for zh* locales, English for everything else. Keys are
// flat dot names; a value may be { one, other } for count-dependent wording.

const STRINGS = {
  en: {
    "brand.subtitle": "Remote access",
    "nav.environments": "Environments",
    "nav.sessions": "Sessions",
    "nav.licenses": "Licenses",

    "pairing.title": "Pair this browser",
    "pairing.lead": "On the phone, open ZeroTermux, go to Settings and Remote access, tap Pair a browser, and type the six-digit code it shows into the field below.",
    "pairing.code": "Pairing code",
    "pairing.submit": "Pair",
    "pairing.hint": "The code works once and expires after five minutes.",
    "pairing.wrong_code.one": "Wrong code. {count} attempt left.",
    "pairing.wrong_code.other": "Wrong code. {count} attempts left.",
    "pairing.wrong_code_locked": "Wrong code. The code is locked; generate a new one on the phone.",
    "pairing.expired": "The code expired. Generate a new one on the phone.",
    "pairing.unavailable": "There is no active code. Start pairing on the phone.",
    "pairing.already_paired": "This browser is already paired.",
    "pairing.failed": "Pairing failed. Try again.",

    "env.title": "Environments",
    "env.empty": "No environments yet. Environments created on the phone appear here.",
    "env.colName": "Name",
    "env.colDistribution": "Distribution",
    "env.colRuntime": "Runtime",
    "env.colStatus": "Status",
    "env.colStorage": "Storage",
    "env.colActions": "Actions",
    "env.start": "Start",
    "env.stop": "Stop",
    "env.lastStarted": "Last started {time}",
    "env.lastUsed": "Last used {time}",
    "env.install.Installing": "Installing environment files",
    "env.installWithPhase": "{state} ({phase})",
    "env.install.Interrupted": "Install interrupted; resume it on the phone",
    "env.install.Failed": "Install failed; retry it on the phone",
    "env.installPhase.download": "downloading",
    "env.installPhase.unpack": "unpacking",
    "env.installPhase.setup": "setting up",
    "env.failure.RuntimeCheck": "Runtime check failed",
    "env.failure.InstallNoNetwork": "Install needs a network connection",
    "env.failure.InstallDownload": "Install download failed",
    "env.failure.InstallVerify": "Install verification failed",
    "env.failure.InstallSpace": "Not enough storage",
    "env.failure.InstallFiles": "Environment files failed to install",
    "env.failure.PluginUnavailable": "Runtime plugin unavailable",
    "env.failure.PluginScript": "Plugin script failed",
    "env.failure.Storage": "Cannot read or write environment data",
    "env.failure.DeleteSessions": "Failed to delete sessions",
    "env.failure.DeleteMounts": "Failed to unmount",
    "env.failure.DeleteFiles": "Failed to delete environment files",
    "status.Running": "Running",
    "status.Stopped": "Stopped",
    "status.Ready": "Ready",
    "status.Starting": "Starting",
    "status.Failed": "Failed",

    "sess.title": "Sessions",
    "sess.empty": "No sessions yet.",
    "sess.colSession": "Session",
    "sess.colDirectory": "Directory",
    "sess.colLastCommand": "Last command",
    "sess.colRunning": "Running",
    "sess.colActive": "Last active",
    "sess.new": "New session",
    "sess.open": "Open terminal",
    "sess.running": "Running: {program}",
    "sess.exited": "Exited, code {code}",
    "sess.idle": "Idle",
    "sess.noEnvironment": "Environment {id}",

    "term.back": "Back to sessions",
    "term.connecting": "Connecting…",
    "term.connected": "Connected",
    "term.disconnected": "Connection closed",
    "term.reconnect": "Reconnect",
    "term.exit": "Process exited with code {code}",
    "term.end.session_ended": "The session ended",
    "term.end.overflowed": "Output overflowed; this connection was closed",
    "term.snapshotIncomplete": "Screen content may be incomplete",
    "term.openFailed": "Could not open the terminal",

    "lic.title": "Open-source licenses",
    "lic.note": "The remote web pages are bundled inside the app. Third-party components:",
    "lic.app": "ZeroTermux",
    "lic.appLicense": "GPL-3.0-only",
    "lic.xterm": "xterm.js",
    "lic.xtermPurpose": "Terminal emulator component",
    "lic.xtermLicense": "MIT",
    "lic.purelxc": "PureLXC web interface styles",
    "lic.purelxcPurpose": "Interface styles (styles/), reused from the PurevEP / PureLXC / PureVM projects",
    "lic.purelxcLicense": "MPL-2.0",
    "lic.view": "View license text",
    "lic.xtermDialogTitle": "xterm.js (MIT)",
    "lic.purelxcDialogTitle": "PureLXC styles (MPL-2.0)",

    "common.loading": "Loading…",
    "common.retry": "Retry",
    "common.close": "Close",
    "common.labelValue": "{label}: {value}",
    "err.network": "Network error. Check the connection and try again.",
    "err.auth.required": "Pairing is required first.",
    "err.permission.denied": "Not permitted to do this.",
    "err.not_found": "Nothing was found.",
    "err.request.malformed": "The request was malformed.",
    "err.environment.not_running": "The environment is not running or its files are not ready.",
    "err.session.unavailable": "The session is unavailable.",
    "err.internal_error": "The server failed. Try again later.",
    "err.server": "The server failed. Try again later.",
    "err.generic": "The operation failed. Try again.",

    "footer.credit": "Interface styles from the PurevEP / PureLXC / PureVM projects",
    "footer.licenses": "Licenses",
  },

  zh: {
    "brand.subtitle": "远程访问",
    "nav.environments": "环境",
    "nav.sessions": "会话",
    "nav.licenses": "许可证",

    "pairing.title": "配对浏览器",
    "pairing.lead": "在手机上打开 ZeroTermux，进入设置里的远程访问，点配对新设备，把显示的六位配对码输入到下面。",
    "pairing.code": "配对码",
    "pairing.submit": "配对",
    "pairing.hint": "配对码只能使用一次，五分钟内有效。",
    "pairing.wrong_code.one": "配对码不正确，还可以尝试 {count} 次。",
    "pairing.wrong_code.other": "配对码不正确，还可以尝试 {count} 次。",
    "pairing.wrong_code_locked": "配对码不正确，已锁定，请在手机上重新生成。",
    "pairing.expired": "配对码已过期，请在手机上重新生成。",
    "pairing.unavailable": "当前没有可用的配对码，请在手机上开始配对。",
    "pairing.already_paired": "此浏览器已配对。",
    "pairing.failed": "配对失败，请重试。",

    "env.title": "环境",
    "env.empty": "还没有环境。在手机上创建环境后这里会显示。",
    "env.colName": "名称",
    "env.colDistribution": "发行版",
    "env.colRuntime": "运行方式",
    "env.colStatus": "状态",
    "env.colStorage": "存储",
    "env.colActions": "操作",
    "env.start": "启动",
    "env.stop": "停止",
    "env.lastStarted": "上次启动 {time}",
    "env.lastUsed": "最近使用 {time}",
    "env.install.Installing": "正在安装环境文件",
    "env.installWithPhase": "{state}（{phase}）",
    "env.install.Interrupted": "安装已中断，在手机上继续",
    "env.install.Failed": "安装失败，在手机上重试",
    "env.installPhase.download": "下载中",
    "env.installPhase.unpack": "解压中",
    "env.installPhase.setup": "配置中",
    "env.failure.RuntimeCheck": "运行方式检查未通过",
    "env.failure.InstallNoNetwork": "安装需要网络连接",
    "env.failure.InstallDownload": "安装下载失败",
    "env.failure.InstallVerify": "安装文件校验失败",
    "env.failure.InstallSpace": "存储空间不足",
    "env.failure.InstallFiles": "环境文件安装失败",
    "env.failure.PluginUnavailable": "运行环境插件不可用",
    "env.failure.PluginScript": "插件脚本执行失败",
    "env.failure.Storage": "无法读写环境数据",
    "env.failure.DeleteSessions": "删除会话失败",
    "env.failure.DeleteMounts": "卸载挂载点失败",
    "env.failure.DeleteFiles": "删除环境文件失败",
    "status.Running": "运行中",
    "status.Stopped": "已停止",
    "status.Ready": "就绪",
    "status.Starting": "启动中",
    "status.Failed": "失败",

    "sess.title": "会话",
    "sess.empty": "还没有会话。",
    "sess.colSession": "会话",
    "sess.colDirectory": "目录",
    "sess.colLastCommand": "最近命令",
    "sess.colRunning": "运行中",
    "sess.colActive": "最近活动",
    "sess.new": "新建会话",
    "sess.open": "打开终端",
    "sess.running": "运行中：{program}",
    "sess.exited": "已退出，退出码 {code}",
    "sess.idle": "空闲",
    "sess.noEnvironment": "环境 {id}",

    "term.back": "返回会话",
    "term.connecting": "正在连接…",
    "term.connected": "已连接",
    "term.disconnected": "连接已断开",
    "term.reconnect": "重新连接",
    "term.exit": "进程已退出，退出码 {code}",
    "term.end.session_ended": "会话已结束",
    "term.end.overflowed": "输出超出缓冲，此连接已断开",
    "term.snapshotIncomplete": "屏幕内容可能不完整",
    "term.openFailed": "无法打开终端",

    "lic.title": "开源许可",
    "lic.note": "远程网页随应用一起打包，其中的第三方组件：",
    "lic.app": "ZeroTermux",
    "lic.appLicense": "GPL-3.0-only",
    "lic.xterm": "xterm.js",
    "lic.xtermPurpose": "终端模拟器组件",
    "lic.xtermLicense": "MIT",
    "lic.purelxc": "PureLXC 网页界面样式",
    "lic.purelxcPurpose": "界面样式表（styles/），复用自 PurevEP / PureLXC / PureVM 项目",
    "lic.purelxcLicense": "MPL-2.0",
    "lic.view": "查看许可证全文",
    "lic.xtermDialogTitle": "xterm.js（MIT）",
    "lic.purelxcDialogTitle": "PureLXC 样式（MPL-2.0）",

    "common.loading": "加载中…",
    "common.retry": "重试",
    "common.close": "关闭",
    "common.labelValue": "{label}：{value}",
    "err.network": "网络错误，请检查连接后重试。",
    "err.auth.required": "需要先在手机上配对。",
    "err.permission.denied": "权限不足，无法执行此操作。",
    "err.not_found": "没有找到对应的内容。",
    "err.request.malformed": "请求格式不正确。",
    "err.environment.not_running": "环境未运行或文件未就绪，无法打开会话。",
    "err.session.unavailable": "会话已不可用。",
    "err.internal_error": "服务器出错，请稍后重试。",
    "err.server": "服务器出错，请稍后重试。",
    "err.generic": "操作失败，请重试。",

    "footer.credit": "界面样式来自 PurevEP / PureLXC / PureVM 项目",
    "footer.licenses": "许可证",
  },
};

let locale = "en";
let strings = STRINGS.en;
let relativeTime = null;

export function initI18n() {
  const tag = navigator.language || "en";
  locale = tag.toLowerCase().startsWith("zh") ? "zh" : "en";
  strings = STRINGS[locale];
  relativeTime = new Intl.RelativeTimeFormat(locale === "zh" ? "zh-CN" : "en", { numeric: "auto" });
  document.documentElement.lang = locale === "zh" ? "zh-CN" : "en";
}

export function currentLocale() {
  return locale;
}

/** Looks up [key]; {name} placeholders are filled from vars. {one,other} picks by vars.count. */
export function t(key, vars) {
  let value = strings[key];
  if (value == null) value = STRINGS.en[key];
  if (value == null) return key;
  if (typeof value === "object") {
    const count = Number(vars?.count ?? 0);
    value = count === 1 ? value.one : value.other;
  }
  if (vars) {
    for (const [name, replacement] of Object.entries(vars)) {
      value = value.replaceAll(`{${name}}`, String(replacement));
    }
  }
  return value;
}

/** Epoch millis → localized relative time ("3 分钟前" / "3 minutes ago"). */
export function relTime(epochMillis) {
  if (!epochMillis) return "";
  const diffSeconds = Math.round((epochMillis - Date.now()) / 1000);
  const abs = Math.abs(diffSeconds);
  if (abs < 45) return relativeTime.format(0, "second");
  if (abs < 3600) return relativeTime.format(Math.round(diffSeconds / 60), "minute");
  if (abs < 86400) return relativeTime.format(Math.round(diffSeconds / 3600), "hour");
  return relativeTime.format(Math.round(diffSeconds / 86400), "day");
}
