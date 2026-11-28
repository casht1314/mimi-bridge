# Mimi Bridge

[中文](#中文说明) | [English](#english) | [下载最新版 APK (Releases)](https://github.com/casht1314/mimi-bridge/releases/latest)

---

## 中文说明

**Mimi Bridge** 是一款开源、纯端侧运行的 Android 应用，用于将**小米运动健康（中国大陆区 `cn`）**云端个人健康数据同步至本机 **Android Health Connect**。适用于国行小米手表/手环等设备在无法直接写入 Health Connect 时的旁路云端同步场景。

> **快速下载**：前往 [Releases 页面](https://github.com/casht1314/mimi-bridge/releases/latest) 下载已签名的最新版 `mimi-bridge-v0.1.0.apk`（支持 Android 9.0 及以上）。

### 支持的 10 项指标

- 步数（`StepsRecord`）
- 距离（`DistanceRecord`）
- 活动热量（`ActiveCaloriesBurnedRecord`，独立热量流优先覆盖步数附带热量）
- 心率（`HeartRateRecord`）
- 静息心率（`RestingHeartRateRecord`）
- 睡眠与四阶段分期（`SleepSessionRecord`：深睡 / 浅睡 / REM / 清醒，缺失真实分期时不伪造时间轴）
- 血氧（`OxygenSaturationRecord`）
- 体重（`WeightRecord`）
- 体脂率（`BodyFatRecord`）
- 运动记录（`ExerciseSessionRecord`）

### 核心特性

- **内置官方 WebView 登录**：纯加载小米官方登录页（零脚本注入），支持切换桌面版二维码扫码、短信/密码登录与官方二次验证，原生读取登录 Cookie。
- **端侧安全存储**：`userId`、`passToken` 及可选 `deviceId` / `User-Agent` 使用 Android Keystore AES-GCM 加密保存在应用私有存储；会话 Cookie 与 `ssecurity` 仅驻留内存；严格执行 HTTPS 精确主机白名单与禁止任意重定向。
- **幂等防重账本**：基于本地 Room 账本记录每条数据的稳定 `clientRecordId`、内容指纹与递增 `clientRecordVersion`，内容未变自动跳过，同日修订自动更新，批量写入失败时自动降级为逐条写入。
- **周期后台同步**：支持 `30 分钟 / 1 小时（默认）/ 3 小时 / 仅手动`，采用 WorkManager 唯一任务与进程级 `Mutex` 串行执行，避免手动与后台冲突。

### 使用步骤

**操作流程**：`① 点击「小米官方网页登录」` ➔ `② 切换「桌面版/扫码」并用米家 App 扫码` ➔ `③ 返回主页「申请权限」允许写入` ➔ `④ 点击「立即同步」并设置后台周期`

<table>
  <tr>
    <td align="center"><b>① 主页入口</b></td>
    <td align="center"></td>
    <td align="center"><b>② 桌面版扫码登录</b></td>
    <td align="center"></td>
    <td align="center"><b>③ 授予 Health Connect 权限</b></td>
  </tr>
  <tr>
    <td align="center"><img src="docs/images/step1-home.jpg" width="220" alt="Mimi Bridge 主页" /></td>
    <td align="center"><h1>➔</h1></td>
    <td align="center"><img src="docs/images/step2-qr-login.jpg" width="220" alt="小米官方网页扫码登录" /></td>
    <td align="center"><h1>➔</h1></td>
    <td align="center"><img src="docs/images/step3-permissions.jpg" width="220" alt="Health Connect 应用访问权限" /></td>
  </tr>
</table>

1. 前往 [Releases](https://github.com/casht1314/mimi-bridge/releases/latest) 下载并安装应用，点击 **「小米官方网页登录（支持扫码/短信）」** 完成登录（亦支持在折叠区「高级：手动输入凭证」中填写）。
2. 点击 **「申请权限」**，在系统 Health Connect 页面勾选「全部允许」或按需授予指标写入权限（应用仅拉取并写入已授权的子集）。
3. 点击 **「立即同步」** 完成首次回看（默认回看最近 7 天，后续从水位重叠回看 2 天接收补传与修订）。
4. 按需选择后台同步周期，并在国产 ROM（如 HyperOS / OriginOS / ColorOS / HarmonyOS 等）上点击 **「电池优化白名单」**，将应用设为允许后台运行与自启动，以减少系统休眠对 WorkManager 周期调度的延迟。

> **使用注意点**
> - **扫码工具**：推荐使用 **米家 App** 扫码登录（**注意：不是「小米运动健康」App**；小米手机/平板也可通过「设置 > 小米账号」扫码）。
> - **登录页空白处理**：如果打开网页登录时页面无内容或显示空白，点一下顶部的 **「桌面版/扫码」** 即可正常显示二维码登录页。
> - **手动提取兜底**：扫码确认后若页面停留在空白页未自动返回，点击右上角 **「完成并提取」** 即可保存凭证并返回主页。

### 隐私声明

- **100% 本地端侧运行**：手机直接通过 HTTPS 连接小米官方接口（`account.xiaomi.com`、`sts-hlth.io.mi.com`、`hlth.io.mi.com`）并写入本机 Health Connect。
- **无第三方服务器、无埋点收集**：不包含任何中转后端、统计分析或广告 SDK。
- **脱敏日志**：应用日志与「复制诊断摘要」仅包含阶段、脱敏诊断码和条数统计，不包含任何账号凭证、Token、完整跳转 URL 或具体健康数值。

### 免责声明

- 本项目为独立开源社区项目，与小米科技有限责任公司（Xiaomi Inc.）及其关联公司**无任何隶属、合作或官方授权关系**。
- 仅限用户用于同步和备份**本人名下**的健康数据，严禁用于未授权访问或商业用途。
- 如权利人认为本项目存在权益争议，请通过 GitHub Issue 或仓库维护者公开联系方式与我们联系，我们将在核实后及时配合处理或下架相关内容。

### 致谢

- 云端协议签名、Nonce 派生与 RC4-drop1024 加密流程参考了基于 MIT 协议开源的上游项目 `mi-fitness-mcp`（[MIT License](LICENSE)）。

### 从源码构建与签名

```bash
# 运行全部 JVM 单元测试（使用 docs/protocol-vectors.json 合成测试向量）
./gradlew :app:testDebugUnitTest

# 构建 Debug APK
./gradlew :app:assembleDebug

# 构建 Release APK（已开启 R8 代码压缩与资源裁剪）
./gradlew :app:assembleRelease
```

如需构建已签名的 Release APK，可在仓库根目录创建**未入库**的 `keystore.properties`（已被 `.gitignore` 忽略），或设置环境变量 `MIMI_KEYSTORE_FILE` / `MIMI_KEYSTORE_PASSWORD` / `MIMI_KEY_ALIAS` / `MIMI_KEY_PASSWORD`：

```properties
storeFile=release.jks
storePassword=YOUR_STORE_PASSWORD
keyAlias=mimi-bridge
keyPassword=YOUR_KEY_PASSWORD
```

---

## English

**Mimi Bridge** is an open-source, fully on-device Android application that syncs personal health data from **Mi Fitness (Mainland China `cn` region)** directly into **Android Health Connect**.

> **Download**: Get the latest signed APK from [GitHub Releases](https://github.com/casht1314/mimi-bridge/releases/latest).
> **Quick Flow**: `① Official WebView Login` ➔ `② Switch to "桌面版/扫码" & scan QR with Mi Home app` ➔ `③ Grant Health Connect Permissions` ➔ `④ Tap "立即同步" (Sync Now)`
> **Important Notes**:
> - For QR login, use the **Mi Home app (米家)** — **NOT** the Mi Fitness app (小米运动健康).
> - If the WebView login page appears blank/empty, tap **"桌面版/扫码"** in the top bar to reload in desktop mode.

### Supported Metrics (10)

Steps, Distance, Active Calories (explicit calorie stream overrides step-derived fallback), Heart Rate, Resting Heart Rate, Sleep Sessions & 4-stage sleep stages (Deep / Light / REM / Awake without fabricating missing stages), Blood Oxygen (SpO2), Weight, Body Fat Percentage, and Exercise Sessions.

### Highlights

- **Official WebView Login**: Loads the official Xiaomi login page with zero script injection, supporting desktop QR code login, SMS/password login, and native 2FA flows.
- **On-Device Security**: Credentials are encrypted with Android Keystore AES-GCM in private app storage. Session cookies and `ssecurity` stay in memory only, protected by a strict HTTPS host allowlist and disabled automatic redirects.
- **Idempotent Sync Ledger**: Uses a lightweight Room ledger (`clientRecordId`, content hash, and incrementing `clientRecordVersion`) to skip unchanged records, update revised days, and fall back to per-record insertion if a batch write fails.
- **Background Scheduling**: Configurable WorkManager periodic sync (`30m / 1h / 3h / Manual only`) serialized with manual sync via a process-wide `Mutex`.

### Privacy & Disclaimer

- **100% On-Device**: Communicates directly over HTTPS between your phone and Xiaomi's official Mainland China endpoints, writing directly to local Health Connect. No third-party backend, no analytics, and no telemetry.
- **Disclaimer**: Independent open-source project not affiliated with, endorsed by, or associated with Xiaomi Inc. Intended solely for syncing your own personal health data. Rights holders may contact the maintainer via GitHub Issues for prompt review or takedown.
- **Acknowledgements**: Cloud protocol signing and RC4-drop1024 primitives are informed by the MIT-licensed upstream project `mi-fitness-mcp`.
