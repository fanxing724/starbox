# 发版流程

每次对外发布按这个清单走，避免漏改 `update.json` 或忘了同步版本号。

## 1. 改版本号

`app/build.gradle.kts`：

```kotlin
versionCode = 60          // 单调递增，应用内只认它
versionName = "0.9.50"    // 展示用
```

两处必须一起改，漏一个会出现「提示有新版本但装完没变化」。

## 2. 构建 + 测试

```bash
./gradlew testDebugUnitTest     # 63 项 JVM 单测
./gradlew assembleRelease       # 正式包（本机有 keystore.properties）
```

产物：`app/build/outputs/apk/release/app-release.apk`。
没有 `keystore.properties` 时 release 是未签名包，不能用于分发。

## 3. 上传安装包

把 APK 上传到共享存储，得到公开直链。当前用的通道：

```
POST https://<storage>/storage/v1/object/ai-files/uploads/<文件名>
Header: apikey / Authorization: Bearer <同一 key>
```

命名规则 `starbox-<versionName>.apk`（如 `starbox-0.9.50.apk`），**不要用时间戳**，否则 `update.json` 一改就得换名。

## 4. 更新 update.json

仓库根目录的 `update.json`，应用读取 7 个字段，其中 6 个必填、`mirror` 可留空字符串：

| 字段 | 说明 |
|---|---|
| `versionCode` | 必须大于上一版，应用只比对这个数字 |
| `versionName` | 展示与文件名对应 |
| `notes` | 更新说明，直接显示在更新弹窗里 |
| `url` | APK 公开直链（主） |
| `mirror` | 备用直链，可为 `""`；主链接失败才用 |
| `size` | 字节数，必须精确，对不上会拒装 |
| `sha256` | 小写 hex，对不上会拒装 |

```bash
sha256sum app/build/outputs/apk/release/app-release.apk
stat -c %s app/build/outputs/apk/release/app-release.apk
```

> 校验不通过时应用不会安装，所以 size/sha256 一定从**实际上传的那个文件**取，不要从本地包想当然复制。

## 5. 提交并打标签

```bash
git add -A && git commit -m "release 0.9.50"
git tag v0.9.50 && git push origin main --follow-tags
```

打 `v*` 标签会触发 CI 自动发 Release（含 debug/release 包与 SHA256SUMS.txt）。
注意：CI 的 release 包是 CI 调试签名，**不能**覆盖本机正式签名的安装，`update.json` 里用的应是本机正式包。

## 6. 自测一遍更新链路

1. 装一版旧版本（或把 `versionCode` 改小重装）。
2. 确认新 `update.json` 已推上 main。
3. 打开应用 → 应弹更新提示；点「立即更新」走完下载 → 校验 → 系统安装器。
4. 在 **设置 → 关于 → 检查更新** 再点一次，应提示已是最新。

## 常见坑

- `versionCode` 只增不减：回滚发布会让更新链断裂。
- 忘了上传就改 `update.json`：用户会看到更新但下载 404。
- 上传后改了文件又没改 `size`/`sha256`：校验失败被拒装。
- 清单拉取失败：应用会自动回退 jsDelivr CDN；两边都挂才会提示检查更新失败。
