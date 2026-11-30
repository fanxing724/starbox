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
