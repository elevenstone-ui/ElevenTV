# 代码审查报告 — 全量审查（基线 2.1.68 / versionCode 72）

## 审查概览

- 审查目标：`ElevenTV-2.0-src/app/src/main`（60 个 Kotlin 文件，19,710 行）+ 相关测试
- 审查范围：**全量**（非 diff；仓库无 git，无法做差异审查）
- 技术栈：Kotlin / Jetpack Compose for TV / Media3 ExoPlayer 1.11.1 / OkHttp / SMBJ / kotlinx.serialization
- 审查日期：2026-12-10
- 总体评分：**7.5 / 10**
- 合并建议：**⚠️ 修改后可合并**（3 个 Major 影响主链路可用性与体验，无 Critical）

### 门禁结果（G0）

```
pre_review.sh 全量：通过 15 项 · 提示 0 项 · 阻断 0 项
单测 160 tests / 0 failures / 0 errors
versionCode=72  versionName=2.1.68-webdav
APK：v2 签名 verified，zip 完整，21,016,482 字节
```

---

## 风险摘要

代码工程质量明显高于同类个人项目：注释解释「为什么」而非「做什么」，并发原语（`SaveGate` 版本闸门、`Mutex`、CAS、`@Volatile`、`ConcurrentHashMap`）用得**正确而非装饰**，持久化有 `tmp + fd.sync() + ATOMIC_MOVE` 的原子写与损坏隔离。

真正的风险不在「写得乱」，而在**三个跨层的边界处理缺口**，且都集中在「失败路径」：

1. **网络层取消无效**（M-3）：`Http` 用阻塞 `execute()`，协程取消中断不了；又没有 `callTimeout`。一个慢速吐字节的源就能让直播页永远停在「刷新中…」、刷新按钮永久禁用——用户只能杀进程。这是本次审查**最该先修的一条**。
2. **失败结果被当成成功结果缓存**（M-1）：外挂字幕的目录清单超时后写入了空表，导致整季自动连播都拿不到外挂字幕。
3. **偏好恢复被字幕逻辑短路**（M-2）：没有文本轨的文件，记住的音轨选择永远不生效。

三者共同根因：**主路径被反复真机验证过，失败路径没有对应测试**。160 条单测全部落在 data 层的纯逻辑（M3U / IPTV / 探测 / 搜索 / 文件名解析 / 存储），播放器层 0 条——这正是「改了播放器只能靠电视试」的结构性原因（见架构评估）。

---

## 关键问题（Major）

### [M-1] 外挂字幕目录缓存被「超时」污染，整季自动连播拿不到外挂字幕 — 🟠 Major

- 位置：`ui/player/PlayerState.kt:1224-1236`（`siblingNamesOf`），超时常量 `:1597` = 1,200ms
- 问题：
  ```kotlin
  val names = withTimeoutOrNull(SUBTITLE_SCAN_TIMEOUT_MS) { ... } ?: emptyList<String>()
  siblingCache[dir] = names          // ← 超时得到的 emptyList 也被当成「这个目录确实没有字幕」写进缓存
  ```
  `SUBTITLE_SCAN_TIMEOUT_MS` 只有 1.2 秒，而同一文件的注释里明确写着「NAS 机械盘唤醒要 5~8 秒」（`:1612`）。**首次列目录几乎必然超时**，于是空表被永久缓存到该目录名下。之后同一季每一集的 `siblingNamesOf` 都命中这份空缓存，外挂字幕整季消失，直到用户退出播放器重进。
- 根因：把「没查到」与「查到了、是空的」压成同一个值（`emptyList`），共用一个无 TTL 的缓存键。类里其他缓存（`LiveProbeService`）都做了 TTL 与失败不缓存，唯独这里没有。
- 正确方案：**只有真正拿到清单才写缓存**，失败/超时返回空但**不落缓存**，下次换集自然重试。

  ```kotlin
  private suspend fun siblingNamesOf(target: MediaFile): List<String> {
      val dir = target.path.substringBeforeLast('/', "")
      siblingCache[dir]?.let { return it }

      // null = 超时或异常（没查到）；emptyList = 查到了但目录里确实没别的文件。
      // 两者必须区分：把「没查到」写进缓存 = 这个目录在本播放会话里永远没有外挂字幕。
      val names: List<String>? = withTimeoutOrNull(SUBTITLE_SCAN_TIMEOUT_MS) {
          runCatching { subtitleSiblings(target) }
              .onFailure { Log.w(TAG, "外挂字幕列目录失败：${it.message}") }
              .getOrNull()
      }
      if (names == null) {
          Log.w(TAG, "外挂字幕列目录超时（${SUBTITLE_SCAN_TIMEOUT_MS}ms），不写缓存，换集时重试")
          return emptyList()
      }
      siblingCache[dir] = names
      return names
  }
  ```
  为什么这样是对的：`runCatching{}.getOrNull()` 让「异常」返回 `null`、「成功但是空」返回 `emptyList`，两种语义在类型上就分开了；负结果不进缓存，等价于给失败加了「无限短 TTL」，下一次必然重试。
- 附带发现：`withTimeoutOrNull` **无法中断**这里的阻塞式 SMB 列目录——超时只是让协程拿到 `null`，底层请求仍在 IO 线程跑完。这不算致命（它会自己结束），但说明「超时」在这里只是**放弃等待**，不是**取消请求**。

---

### [M-2] 没有文本轨的文件，记住的音轨选择永远不恢复 — 🟠 Major

- 位置：`ui/player/PlayerState.kt:1405-1463`（`onTracksChanged`），`:1003-1010`（`restoreAudioPref`）
- 问题：`restoreAudioPref(tracks)` 只被调用于**字幕分支内部**三处（`:1428`、`:1438`、`:1461`）。而它前面有两处提前返回：
  ```kotlin
  val textGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
  if (textGroups.isEmpty()) return          // ← :1411 无字幕轨 → 音轨偏好不再恢复
  ...
  val target = bestGroup ?: return          // ← :1459 没有简体中文字幕 → 同样不恢复
  ```
  后果：**无内嵌字幕的片源（大量电影、部分 remux）永远回到 ExoPlayer 默认的第一条音轨**，用户上次特意选的「国配 / 7.1 原声」每次换集、每次重进都要重选一遍。而有中文字幕的片源表现正常——所以这个问题很难在常规测试中被发现。
- 根因：把「音轨偏好恢复」写在了「字幕自动选轨」的分支里，两个独立关注点被代码结构耦合。作者自己的注释也写了「字幕侧走 onTracksChanged 的 rememberSubtitle 分支，这里只补音轨 override」——意图是解耦，实现却仍耦合。
- 正确方案：**把音轨恢复提到所有字幕分支之前，无条件执行**，并修正「轨道未就绪时不要烧掉 `audioRestored` 标志」这一隐患。

  ```kotlin
  override fun onTracksChanged(tracks: Tracks) {
      detectWideGamut(tracks)
      // 音轨恢复与字幕逻辑完全独立：无文本轨、无简中字幕的片源同样要恢复。
      restoreAudioPref(tracks)

      if (autoSubtitleApplied || subtitleChosenByUser || subtitleRestored) return
      val textGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
      if (textGroups.isEmpty()) return
      ...
  }

  private fun restoreAudioPref(tracks: Tracks) {
      val label = pendingTrackPref?.audioLabel ?: return
      if (audioRestored) return
      val audioGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
      // 轨道还没解析出来时不要置 audioRestored：否则标志被烧掉，
      // 真正带齐轨道的下一次回调反而不再恢复（这是原实现最隐蔽的坑）。
      if (audioGroups.isEmpty()) return
      audioRestored = true
      val hit = findByLabel(audioGroups, label) ?: return
      applyOverride(hit.first, hit.second)
      Log.i(TAG, "恢复记住的音轨：$label")
  }
  ```
  为什么这样是对的：控制流变成「音轨 → 字幕」两条互不影响的串行链，任何一条提前返回都不再影响另一条；`audioGroups.isEmpty()` 的守卫把「标志消费」绑定到「轨道真的就绪」这个条件上，而不是「回调发生」这个时间点上。

---

### [M-3] 网络层阻塞 `execute()`：取消无效 + 无总超时 → 刷新可永久卡死 — 🟠 Major（优先修）

- 位置：`data/scrape/Http.kt:201`、`:235`（`getWithStatus` / `getWithMeta`）；客户端配置 `:144-182` **无 `callTimeout`**
- 问题：
  ```kotlin
  suspend fun getWithMeta(url: String, headers: Map<String, String>): ResponseMeta =
      withContext(Dispatchers.IO) {
          client.newCall(builder.build()).execute().use { resp -> ... }   // 阻塞，不可中断
      }
  ```
  两处后果：
  1. **取消不生效**。`LiveScreen.refresh()` 在切栏目时会 `refreshJob.cancel()`，但正在阻塞的 `execute()` 不会响应取消，IO 线程被占住，最长 `connectTimeout 15s + readTimeout 20s = 35s`。快速来回切「国内/全球/收藏」会积累多条僵尸请求，且响应体（world 源约 2MB）仍会被完整读完。
  2. **可能永久卡住**。`readTimeout(20s)` 约束的是「两次 socket 读之间」的间隙，不是总时长。一个每 19 秒吐 1 个字节的源永远不会触发超时，`resp.body?.string()` 无限等。由于 `finally { refreshing = false }` 要等协程结束才执行，UI 会**永久停在「刷新中…」**，刷新按钮 `enabled=false` 永久禁用，设置页改源也救不回来——只能杀进程。
- 根因：`Http` 是本项目最早的一层（刮削时代），当时只有「一次请求、调用方自己超时」的需求。后来直播源接进来复用了它，用例从「后台尽力而为」变成了「用户可取消、可感知」的前台请求，但实现没跟着升级。上一轮修 `LiveProbe` 时用的正是 `enqueue + suspendCancellableCoroutine`，同一个坑在 `Http` 里**没有一起修**。
- 正确方案：抽一个可取消的 `executeCancellable`，两处调用替换；并给客户端加 `callTimeout` 兜底。

  ```kotlin
  /** 可取消的 GET：协程取消时直接 call.cancel()，不把 IO 线程堵到超时。 */
  private suspend fun executeCancellable(request: Request): Response =
      suspendCancellableCoroutine { cont ->
          val call = client.newCall(request)
          cont.invokeOnCancellation { runCatching { call.cancel() } }
          call.enqueue(object : Callback {
              override fun onFailure(c: Call, e: IOException) {
                  if (cont.isActive) cont.resumeWithException(e)
              }
              override fun onResponse(c: Call, resp: Response) {
                  // 已在取消后到达的响应直接关掉，避免 body 泄漏
                  if (cont.isActive) cont.resume(resp) else runCatching { resp.close() }
              }
          })
      }

  suspend fun getWithMeta(url: String, headers: Map<String, String> = emptyMap()): ResponseMeta =
      withContext(Dispatchers.IO) {
          val builder = Request.Builder().url(url).get()
          headers.forEach { (k, v) -> builder.header(k, v) }
          runCatching {
              executeCancellable(builder.build()).use { resp ->
                  ResponseMeta(
                      code = resp.code,
                      etag = resp.header("ETag")?.removeSurrounding("\""),
                      lastModified = resp.header("Last-Modified"),
                      body = if (resp.code in 200..299) resp.body?.string() else null,
                  )
              }
          }.getOrElse { e ->
              Log.w(TAG, "请求失败 ${url.redact()}：${e.message}")
              ResponseMeta(code = 0)
          }
      }
  ```
  ```kotlin
  // buildClient() 里补一条：兜住「慢速吐字节」这类 readTimeout 管不到的场景
  .callTimeout(60, TimeUnit.SECONDS)
  ```
  为什么这样是对的：`suspendCancellableCoroutine` 把「回调式 HTTP」桥接成「可取消的挂起函数」，取消时 `call.cancel()` 立刻断开 socket，`withContext` 得以在当前挂起点抛 `CancellationException` 退出；`callTimeout` 则从「单次读」上升到「整通请求」，两种超时维度互补。

---

## 一般问题（Minor）

### [m-1] M3U 中 `#EXTGRP` / `#EXTVLCOPT` 会丢掉前一条 `#EXTINF` 的元数据 — 🟡 Minor

- 位置：`data/iptv/M3UParser.kt:45-52`
- 问题：除 `#EXTINF` 外的所有 `#` 行都把 `pending` 置空。而 VLC 标准导出格式常见：
  ```
  #EXTINF:-1,Channel
  #EXTVLCOPT:http-user-agent=Mozilla/5.0
  http://...
  ```
  此时 `pending` 被清掉，URL 行走到兜底分支 `name = trimmed`，**台名变成整条 URL**，`logo/group/language` 全部丢失。`#EXTGRP:新闻` 同理——它本该提供分组，现在反而毁掉整条记录。
- 根因：为了「避免 EXTINF 与下一段流 URL 错配」而一刀切清空，代价是误伤合法条目内指令（注释里也承认了这个取舍）。
- 正确方案：区分「条目内指令」（保留 pending，甚至利用它）与「新条目前缀」（清空）：

  ```kotlin
  trimmed.startsWith("#", ignoreCase = true) -> {
      when {
          trimmed.startsWith("#EXTINF", ignoreCase = true) -> pending = parseExtinf(trimmed)

          // 条目级指令：出现在 EXTINF 与流 URL 之间，**不能清 pending**
          trimmed.startsWith("#EXTGRP:", ignoreCase = true) -> {
              val grp = trimmed.substringAfter(':').trim()
              pending = pending?.copy(group = grp.ifBlank { pending?.group.orEmpty() })
          }
          trimmed.startsWith("#EXTVLCOPT", ignoreCase = true) -> Unit
          trimmed.startsWith("#KODIPROP", ignoreCase = true) -> Unit

          // 其它指令（#EXTM3U 之外的分段标记等）：按「下一段开始」处理
          else -> pending = null
      }
  }
  ```
  （需把 `Extinf` 改为 `data class` 以支持 `copy`。）
- 为什么值得修：内置 iptv-org 源不用这些指令，但**设置里新增的自定义源**大量来自 VLC/Kodi 导出，用户会看到一串 URL 当台名。

### [m-2] `parseAttrs` 注释与实现不符 — 🟡 Minor

- 位置：`data/iptv/M3UParser.kt:116-121`
- 问题：注释写「这样 `group-title=News & More`（值带空格）也能完整取到」，但正则 `(\S+)` 遇空格即止，实际只取到 `News`。
- 正确方案：要么把注释改成「无引号值只取到第一个空格（规范要求属性必须加引号）」，要么把无引号分支放宽：

  ```kotlin
  // 无引号值：吃到下一个 key= 之前（而非下一个空格），才能容下带空格的值
  Regex("""([a-zA-Z][\w-]*)\s*=\s*(?:"([^"]*)"|(.*?)(?=\s+[a-zA-Z][\w-]*\s*=|$))""")
  ```
  推荐**改注释**：M3U 规范要求属性值加引号，为脏数据放宽正则反而容易吃进后面整段属性。

### [m-3] `PlayerState.onHostPause()` 缺 `released` 守卫 — 🟡 Minor

- 位置：`ui/player/PlayerState.kt:329-332`
- 问题：`if (player.isPlaying) player.pause()`，无 `released` 判断。`LivePlayerState` 上一轮已加守卫，两者不对称。`finish()` 是异步的，`onPause` 若晚于 `onDestroy` 的 `release()` 到达，会操作已 release 的 ExoPlayer 抛 `IllegalStateException`。
- 正确方案：
  ```kotlin
  override fun onHostPause() {
      if (released) return
      runCatching { if (player.isPlaying) player.pause() }
      saveProgress()
  }
  ```
  同时 `saveProgress()` 内部也应加 `if (released) return`（它读 `player.currentPosition`，release 后读会抛）。

### [m-4] `nextEpisode()` 的 `index == -1` 边界会跳回第 1 集 — 🟡 Minor

- 位置：`ui/player/PlayerState.kt:374-378`
- 问题：`val index = ordered.indexOfFirst { it.id == file.id }`，找不到时为 `-1`，`getOrNull(index + 1)` = `getOrNull(0)` → 返回**第 1 集**。一次播放结束时若当前文件已不在 `entry.files` 里（重新扫描后 id 变了），自动连播会跳回开头。
- 正确方案：
  ```kotlin
  private fun nextEpisode(): MediaFile? {
      val ordered = entry.files.sortedBy { it.seasonNumber * 1000 + it.episodeNumber }
      val index = ordered.indexOfFirst { it.id == file.id }
      if (index < 0) return null          // 当前文件不属于这个条目：没有「下一集」
      return ordered.getOrNull(index + 1)
  }
  ```

### [m-5] 焦点每次移动都触发全量重过滤 — 🟡 Minor（性能）

- 位置：`ui/screens/LiveScreen.kt:100-107`
- 问题：`focusedChannelId` 被放进 `remember(channels, probe, isFavoritesTab, focusedChannelId)` 的 key 里，**每按一次方向键**都要对全部频道跑一次 `filter`，并生成新的 List 实例交给 `LazyColumn`。world 源上万台时，可感知的按键延迟。
- 正确方案：焦点豁免只对**那一行**有意义，不需要重算整个列表——把豁免挪到 item 层：

  ```kotlin
  // 过滤时不做焦点豁免
  val aliveChannels = remember(channels, probe, isFavoritesTab) {
      if (isFavoritesTab) channels else channels.filter { probe[it.id] != false }
  }
  // 但仍要保证「焦点所在行」，即使被判无信号也保留一次显示机会：
  // 在 LazyColumn 前把这一行重新插回原位（只在它真被判死时才做，且 O(1) 定位）
  ```
  更简单可靠的等价做法（推荐）：**延迟移除**——探测到 `false` 时不立刻从列表剔除，而是积累到「焦点不在该行」时再剔除（在 `onFocusChanged` 里判定）。若不想改结构，至少用 `derivedStateOf` 包住焦点判断，让列表只在 `probe` 真变化时重算。

### [m-6] 空闲 SMB 连接只在「下次访问」时回收 — 🟡 Minor（资源）

- 位置：`data/smb/SmbClient.kt:342`（`with()` 开头调 `sweep()`）、`:457-465`
- 问题：`sweep()` 只在有 SMB 操作时执行。看完一部两小时的片、之后不再访问 NAS，连接与 `zombies` 里的退休连接会一直挂到进程结束。NAS 侧会看到一条常驻会话（部分 NAS 会在长时间空闲后主动踢，下次起播多一次握手）。
- 正确方案：进程级定时清理，与既有 `appScope` 复用：
  ```kotlin
  // ElevenApp.onCreate 里
  appScope.launch {
      while (true) { delay(60_000); repository.smb.sweepIdle() }
  }
  ```
  （把 `private fun sweep()` 提升为 `fun sweepIdle()`；`with()` 里的调用保留，作为「用前先清」的双保险。）

### [m-7] 折叠态下状态行的「显示 N」与实际行数不符 — 🟡 Minor

- 位置：`ui/screens/LiveScreen.kt:200-207`
- 问题：`shown = filtered.size` 是折叠**前**的数量。默认折叠到 50 台时，屏幕上只有 50 行 + 一行「展开全部」，状态行却说「显示 5000」。且 `hidden > 0` 时该字段被整段跳过，用户看不到「实际只显示了 50 台」。
- 正确方案：新增一个 `visibleCount` 参数，与折叠状态一致：
  ```kotlin
  statusLine(
      shown = visible.size,          // ← 屏幕上真的画了多少行
      total = channels.size,
      collapsed = collapsed,         // 折叠时追加「已折叠至 N 台」
      ...
  )
  ```

### [m-8] 双向按键入口缺少 `repeatCount` 判定 — 🟡 Minor

- 位置：`ui/player/PlayerActivity.kt:214-222` + `PlayerState.kt:492-549`
- 问题：`onKeyDown`/`onKeyUp` 都调 `handleKey`。`PlayerState` 对非 DOWN 返回 `CONSUMED_KEYS.contains(keyCode)`，逻辑正确；但 `onKeyDown` 不判 `event.repeatCount`，长按左右时 seek 会按**系统重复率**触发（部分 ROM 40ms 一次 → 一次长按 seek 上百次，每次 `seekTo`，播放器跟不上）。
- 正确方案：在 seek 分支加节流：
  ```kotlin
  KeyEvent.KEYCODE_DPAD_LEFT -> onHorizontal(-1)
  // onHorizontal 内部
  private var lastSeekAt = 0L
  ...
  if (SystemClock.uptimeMillis() - lastSeekAt < SEEK_REPEAT_THROTTLE_MS) return true
  lastSeekAt = SystemClock.uptimeMillis()
  ```
  （首次按键不受限，只限制重复事件。）

### [m-9] `_liveProbe` 无界增长且跨栏目不清 — 🟡 Minor

- 位置：`data/repo/LocalRepository.kt:1264`（`_liveProbe.update { it + delta }`）
- 问题：整场会话累积所有探过的 `channel.id → alive`，永不清理；`stopProbe()` 只取消任务不清表。world 源上万台、多次切源后，这张表持续变大，且每次 `flush` 都要 `it + delta` 复制整表。
- 正确方案：`startProbe` 时按当前频道集裁剪（`LiveProbeService` 已有 `prune`，把同样策略搬过来）：
  ```kotlin
  override fun startProbe(channels: List<LiveChannel>) {
      probeJob?.cancel()
      if (channels.isEmpty()) return
      val ids = channels.mapTo(HashSet()) { it.id }
      _liveProbe.update { it.filterKeys { k -> k in ids } }   // 丢掉不属于当前栏目的历史项
      ...
  }
  ```

### [m-10] `Scanner.splitByIdentity` 的 O(k²) 簇合并 — 🟡 Minor（边界）

- 位置：`data/scan/Scanner.kt:415-416`
- 问题：双层 `for` 两两比较簇，配合外层「反复合并直到不再变化」的 `loop@`，最坏 O(k³)。正常剧集 k（不同年份簇）很小；但一个「同名文件合集」目录可能让 k 到几十。
- 正确方案：改为并查集（union-find）按「集号集合相交」合并，一次遍历 O(k²) 摊平到 O(k·α)。
- 现状可接受：先登记，等真的出现扫描卡顿再改。

---

## 安全评估

结论：**未发现可利用漏洞**，基础防护到位。

| 检查项 | 结论 |
|---|---|
| 备份泄漏 | `allowBackup="false"` ✅（`servers.json` 不会被 `adb backup` 拖走） |
| 组件暴露 | `PlayerActivity exported="false"` ✅，`MainActivity` 仅 LAUNCHER/LEANBACK ✅ |
| 本地凭证存储 | AES-256-GCM + AndroidKeyStore 硬件保护密钥 ✅；解密失败走 `tryOpen() → null` 并登记 `passwordNeedsRefill`，**不会用空串覆盖原密文** ✅（这是很容易踩的坑，做对了） |
| 日志脱敏 | `Http.redact()` 抹掉 `api_key=` 与 `Bearer` ✅；门禁也检查了日志正文不含凭证字样 ✅ |
| 注入类 | 无 SQL / 无 shell 拼接；SMB 路径与 WebDAV URL 均结构化构造 ✅ |

**需要登记的两条已知风险**（不算缺陷，属于设计取舍，建议在设置页或发布说明里让用户知情）：

1. `android:usesCleartextTraffic="true"` **全局**放开（`AndroidManifest.xml`）。初衷是局域网 WebDAV（群晖默认 5005 无 TLS），但它同时允许**任意** http URL：自定义直播源、图片反代前缀若填 http，则内容可被中间人篡改（播放列表可被换成任意流）。建议改为 `networkSecurityConfig`，只对私网域名段放行（`10.*`/`192.168.*` 无法直接写通配，但可按用户实际域名加白），至少保留全局但**在设置页提示「自定义源请用 https」**。
2. TMDB / Fanart 的 key 经 `buildConfigField` 打进 APK（`BuildConfig.TMDB_API_KEY`）。反编译可提取。单机应用无解，登记即可；若将来开源要注意 `local.properties` 不入库（当前 `local.properties.example` 已隔离 ✅）。

`SecretBox.seal()` 在 Keystore 不可用时**回落明文**并打 WARN——策略正确（不能让人登不上 NAS），但建议把这条 WARN 提升为用户可见的一次性提示，否则用户永远不会知道密码是明文。

---

## 架构评估

### 模块边界与依赖方向：基本健康

```
ui/ (screens, player, components, design)
        ↓ 单向
data/ (repo, iptv, scrape, scan, smb, webdav, store, model, search)
```

- 无反向依赖、无循环依赖。`ui/design` 是纯 token，不依赖任何业务；`data/*` 之间只在 `repo` 层汇聚。
- `PlayerHost` 接口是**很好的一个抽象**：让直播与点播两套状态机共享 Activity 的按键/生命周期分发，新增播放路径不必动已验证的代码。这是本项目架构上最正确的决定之一。
- `ElevenRepository` 接口 + `LocalRepository` 实现，UI 全部依赖接口 ✅。

### 主要风险 1：播放器层依赖具体类，导致整层无法单测（最高优先级的架构债）

`PlayerState` / `LivePlayerState` 的构造入参是 `repo: LocalRepository`（**具体类**）+ `context: Context` + `entry: LibraryEntry`。后果：

- 全项目 **160 条单测 0 条覆盖播放器**——而本报告 4 个 Major 里有 **3 个在播放器**；
- 每次改播放器只能打包上电视试，这正是「代码质量参差」的真实来源：不是不会写，而是**没有反馈回路**。

正确方案：把播放器真正用到的能力收成一个窄接口（只需 6 个方法），`LocalRepository` 实现它：

```kotlin
/** 播放器唯一需要的仓库能力。窄到能用假实现写单测，又不泄漏具体仓库。 */
interface PlayerDeps {
    fun serverOf(serverId: String): SmbServer?
    fun recordOf(entryId: String): PlaybackRecord?
    fun trackPrefOf(fileId: String): TrackPref?
    fun saveProgress(entryId: String, file: MediaFile, positionMs: Long, durationMs: Long)
    fun saveTrackPref(fileId: String, audioLabel: String?, subtitleLabel: String?, subtitleOff: Boolean)
    val smb: SmbPool
}
// LocalRepository : ElevenRepository, PlayerDeps
// PlayerState(context, deps: PlayerDeps, entry, ...)
```

有了它，`onTracksChanged` 的「音轨恢复」「简中选轨」、`onPlayerError` 的分级文案、`nextEpisode` 的边界，全都能用**构造出的 `Tracks` + 假 `PlayerDeps`** 写 JVM 单测——`Tracks` 是 Media3 的普通数据类，JVM 可构造。这一条改进的杠杆率远高于任何局部优化。

### 主要风险 2：巨型 Composable

| 文件 | 行数 | 问题 |
|---|---|---|
| `SettingsScreen.kt` | 1,263 | 单个 `@Composable` 里堆了 20+ 个 `remember`（`keyEdit`/`message`/`diagnosing`/`liveSourceDraft`…），对话框状态与业务卡片混在一处 |
| `PlayerState.kt` | 1,664 | 状态机 + 字幕选轨 + 状态面板 + 数据源构建 + 错误分类，5 个职责 |
| `LocalRepository.kt` | 1,366 | 服务器/扫描/刮削/播放记录/直播/探测 6 个领域挤在一个类 |
| `App.kt` | 610 | 路由 + 焦点返回 + 弹窗编排 |

`SettingsScreen` 建议至少按卡片拆成独立 Composable（`LiveIptvCard`、`PlaybackCard`…），把各自的 `remember` 收进去；`PlayerState` 的「轨道选择」逻辑（`buildAudioOptions`/`buildSubtitleOptions`/`onTracksChanged` 的评分与恢复）可提成 `TrackSelector` 类，纯逻辑，可直接单测。

### 主要风险 3：状态流拓扑

`_library` 用单快照 + 预览批量合并（`LibrarySnapshot`），`settings` 用单流 + `settingsMutex`，`_liveProbe` 用攒批节流（250ms）——这些都是**正确且经过思考**的设计，不是拍脑袋写的。唯一需要收紧的是 `_liveProbe` 的无界增长（见 m-9）。

---

## 测试覆盖评估

| 层 | 单测 | 评价 |
|---|---|---|
| data 层纯逻辑 | 160 条（M3U 11、Iptv 8、Probe 5、Search 12、Filename、JsonStore、SaveGate…） | **良好**，注入式设计（fetch/probe/mapping 参数化）是同规模项目里的优等生 |
| data 层 IO（SMB/WebDAV/Scanner） | 0 | 缺，但成本高，可接受 |
| **播放器层** | **0** | **最大缺口**，见架构风险 1 |
| UI/Compose | 0 | 可接受（TV 焦点逻辑更依赖真机） |

建议补的**最小集**（都是纯逻辑、JVM 可测、且直接覆盖本次发现）：
1. `TrackSelector`（拆分后）：无文本轨时仍恢复音轨；轨道未就绪时 `audioRestored` 不被烧掉；
2. `nextEpisode`：当前文件不在 `entry.files` 时返回 `null`；
3. `M3UParser`：`#EXTINF` + `#EXTVLCOPT` + URL 时台名不被 URL 顶掉；
4. `IptvService`：缓存条目上限与淘汰顺序。

---

## 最该先修什么（按收益/成本排序）

| 顺序 | 项 | 理由 | 成本 |
|---|---|---|---|
| 1 | **M-3** `Http` 可取消 + `callTimeout` | 唯一可能让界面永久卡死的问题；同一模式在 `LiveProbe` 已有现成实现，照抄即可 | 小 |
| 2 | **M-1** 字幕目录缓存不落失败结果 | 一行 `?:` 改成 `?.`；影响整季体验 | 极小 |
| 3 | **M-2** 音轨恢复提前 + 标志守卫 | 控制流重构，改完建议配 2 条单测 | 小 |
| 4 | **m-1/m-2** M3U 条目内指令 | 自定义源可用性的直接体现 | 小 |
| 5 | **m-3/m-4** 生命周期与边界守卫 | 各 1~2 行，纯防御 | 极小 |
| 6 | **架构：`PlayerDeps` 窄接口** | 一次投入，长期把 3 个 Major 类问题变成可单测 | 中 |
| 7 | m-5 ~ m-10 | 按真机现象决定是否处理 | 中 |

---

## 验证建议

**M-3（网络取消）**
1. 在设置里把「国内源」改成一个**故意很慢**的地址（例如一个会 hang 的 http 服务），进直播页点刷新，然后立刻切到「全球」；
2. 期望：切栏目后 1 秒内新栏目正常加载，`logcat` 里旧请求立刻打印失败（`Canceled`），不出现两条同时进行数十秒的请求；
3. 再回到「国内」点刷新，期望「刷新中…」在 60 秒（`callTimeout`）内一定能退出，按钮恢复可用。

**M-1（字幕缓存）**
1. 让 NAS 处于休眠（或拔网线 10 秒后接回），进某部剧**第 1 集**，让它列目录超时；
2. 退回，进**第 2 集**（同目录），期望外挂字幕仍能被挂上（修复前不会）；
3. `logcat` 期望看到「列目录超时…不写缓存」，而不是静默命中空缓存。

**M-2（音轨恢复）**
1. 找一部**没有内嵌字幕**的片子（或一部只有英文字幕的），把音轨切到第 2 条，退出；
2. 重进同一集，期望仍停在第 2 条音轨（修复前会回到第 1 条）；
3. 再换一集，期望同样保持。

**m-1（M3U）**
在设置里加一个自定义源（选国内），内容为：
```
#EXTM3U
#EXTINF:-1 tvg-logo="http://x/1.png" group-title="新闻",测试台A
#EXTVLCOPT:http-user-agent=Mozilla/5.0
http://example.com/a.m3u8
```
期望列表里台名是「测试台A」、带分组「新闻」（修复前台名会显示成 `http://example.com/a.m3u8`）。

---

## 与门禁的衔接

本次审查发现的问题，有 **3 条可以固化成门禁或基线**，避免下次重新踩：

1. `pre_review.sh` 增加一条 **P0 判据检查**：`withContext(Dispatchers.IO)` 内出现 `.execute()` → 阻断（当前 4 处，其中 `Http.kt` 2 处属本次 M-3，`DavHttp.kt` 1 处需一并确认）。棘轮基线先设 4，修一处减一。
2. `PlayerState` 抽出 `PlayerDeps` 后，把「播放器层 0 单测」从架构债变成可执行清单。
3. 审查模板里加一节「失败路径」：凡是新增缓存 / 新增网络请求 / 新增偏好读写，必须回答「失败时写不写缓存」「取消时状态谁来复位」——本次 3 个 Major **全部**属于这一类。

---

*审查人：代码审查专家（Senior Code Reviewer）｜审查方式：静态扫描 + 全量精读 + 门禁实证*
