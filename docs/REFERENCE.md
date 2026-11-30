# 参考实现与借鉴记录

starbox 的协议与引擎设计参考过若干开源项目。这里记录**参考了什么、借鉴了哪一条、为什么这么改**，
避免日后看代码时不知道某个阈值从何而来。

## GeZi-downloader（鸽子下载）

- 仓库：<https://github.com/huaotem-bot/GeZi-downloader>
- 形态：Windows 桌面端，.NET Framework 4.8 + WPF，C#，AGPL-3.0
- 覆盖网盘：夸克 / UC / 阿里云盘 / 迅雷云盘
- 与 starbox 的关系：同赛道、同许可证，且它自述参考 LinkSwift / YunX / wenxi —— 与 starbox 的参考来源同源。
  **只借鉴机制与思路，未复制其源代码**（语言与平台都不同）。

### 已借鉴（0.9.51）

| 它的机制 | starbox 的落地 | 差异与理由 |
|---|---|---|
| `PanConnBudget`：按网盘给并发预算 | `Drive.connBudget` + `ChunkMath.connBudget()`，迅雷 16 / 阿里 64 / UC 256 / 夸克 512，与用户设置取小 | 它 README 写 512/256/64/16，但主干代码里四家都写成 4096「测试期取值」。我们取的是它 README 里那组有实测依据的值，并按移动端场景保守化 |
| 多任务软上限 `预算/任务数×2`，保底 16 | 同上函数内实现 | 保底避免「两个迅雷任务各分 8 条」假死；保底不会超过用户设置或盘预算 |
| `SlowWatchdog`：相对中位数判慢 | `ChunkMath.slowAction()` + 每 2s 一个测速窗 | 它用「在飞中位数×0.5」与 4KB/s 死亡底线，我们照此实现；换线前还要算「剩余/速度 > 握手成本」，收尾（剩余 ≤1MB）成本抬到 5s |
| 慢连接换线不耗失败计数 | `Chunk.slowSwitches` 独立计数，上限 3，换线不退避 | 与失败换线 `switches` 分开，避免慢线把正式重试额度吃光 |
| `RangeDowngradeGate`：容忍偶发 200 | `RangeGate`（60s 窗口 / 3 次）+ `RangeIgnored` 短退避重试 | 它超限后回退单流；我们**不回退单流**——多分片已经写到各自偏移，改单流会损坏文件，所以超限后明确报错 |

### 协议侧对照（迅雷 / UC / 夸克）

读它的 Provider 实现后，对 starbox 现有做法的印证与修正：

| 事项 | 它的做法 | starbox 的结论 |
|---|---|---|
| 迅雷 clientId | 写死 `Xqp0kJBXWhwaTpB6`（取自网页 JS 的按 host 分支表） | **与我们同值**，互相印证；它另记 `pan.xlpan.com` 用 `XseEZG9_7KHMCmS1`，旧 `Xp6vsxz_7IYVw2BB` 已失效 |
| 迅雷是否免转存 | README 标「免转存」，代码里**无条件 restore → 个人盘取链** | 与我们实测一致：**分享文件必须先转存**。它的 README 这条不可信 |
| 迅雷桌面头 | API 请求**禁带** `Sec-Ch-Ua*`（带了会被判移动端），只有网页令牌刷新才带 | 我们现状恰好一致（只有 `XlToken` 取 HTML 时带）。**别为了「统一」给 API 也加上** |
| 迅雷取链字段 | `web_content_link` → `links[application/octet-stream].url` → `medias[].link.url` → `download_url` | 已借鉴，见 `XunleiDrive.pickLink()` |
| 迅雷令牌过期 | 删掉 `localStorage` 里的 `captcha_*` 键再 Reload，逼页面重签 | 已借鉴，见 `XlToken`。只 Reload 不删键，页面可能认为还没到期而不重签 |
| 迅雷纯 HTTP 签名 | App 体系：10 条盐链式 md5 生成 `captcha_sign`，可完全脱离 WebView | **不采纳**：那是 App clientId（`Xp6vsxz_7IYVw2BB`）+ App 版本号体系，签出来的令牌不通用网页 `pan_token`；盐与版本一轮换就废 |
| UC 直链 | 登录态（`__pus`+`__puus`）+ `pc-api.uc.cn` + POST `file/download`，三组 query 择优 | 与我们的游客 `__pugs` + GET 链路**互补**，它没有游客方案。另实测：`pc-api.uc.cn` 不需要 CSRF，`drive.uc.cn` 才要（那是前端路由） |
| 夸克身份参数 | query 必须带 `sys=win32` 与 `ve=<版本>`，缺版本号会被降级成游客/网页身份 | 已核对：我们的取链请求本来就带 `sys=win32&ve=…`，无需改。另它用「不带 `__puus` 请求 config 接口」让服务端重下发新 `__puus`（约 3 小时到期）做静默续期，这条我们还没做 |
| 直链寿命 | 单一真源：服务端 300s，本地缓存 240s（**缓存必须短于有效期**） | 我们的网页令牌已按 `exp - 20s` 判可用；直链本身的寿命管理还没做，列为待办 |
| 转存副本清理 | 任务到**终态**才删副本，早删会让 CDN 回源、速度掉到 1MB/s | 我们目前不自动删临时转存目录，保持现状；若将来加清理，必须等任务终态 |

### 待办（从它那边看到、但我们还没做的）

- 迅雷 `deviceId` 在 localStorage 与 Cookie 里可能是两份不同值，重试时需要同步 header 与 query，否则报 `device not match`。
- 夸克 `__puus` 静默续期（401/412 时先续期再判失效）。
- 直链寿命单一真源 + 缓存 TTL 短于有效期。
- 凭据存储 fail-closed（加密失败拒绝落明文）与版本化迁移。

### 评估后暂不借鉴

- **统一共写落盘 + 机械盘写合并**：它针对 HDD 寻道做大批量合并写。Android 是 UFS 闪存，没有寻道成本，
  且我们走 MediaStore，`IS_PENDING` 提交流程与「预分配暴露零填充文件」都不适用。
- **DPAPI 加密凭据**：Windows 专有 API。Android 对应物是 Keystore / EncryptedSharedPreferences，
  值得学的是它的 **fail-closed**（加密失败拒绝落明文）与版本化前缀迁移，这块留待后续单独做。
- **连接爬山（ConnectionClimber）**：动态加并发找拐点。我们已有坏节点黑名单与换线上限，
  再叠一层自适应会让「为什么突然变慢」更难排查，等按盘预算跑稳后再评估。
- **固化第三方 DLL / 内嵌 WebView2**：与 starbox「零 native、不打包 .so」的原则冲突，不学。

### 读它代码时发现的坑（提醒别照抄）

- README 的并发预算与主干代码不一致（代码里四家全 4096）。
- `SpeedTier` 与 `ConnectionClimber` 注释里的拐点数据互相矛盾（3000 vs 4096 对应同一速度）。
- `OPTIMIZATION-STATUS.md` 的测试项数与默认值已过期。
- 「零 NuGet」自 2.4.0 引入 WebView2 后已不成立。
- HDD 相关性能数字自称是按 10ms 寻道**估算**，不是实测。

## 其它参考

协议层面的公开参考实现见 [NOTICE](../NOTICE) 与 README 的「参考与致谢」。
凡是借鉴了具体机制的，都在对应代码的 KDoc 里标了出处，方便回溯。
