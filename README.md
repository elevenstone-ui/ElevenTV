# ElevenTV 2.0

一个面向 Android TV 的本地媒体库应用。它把局域网 NAS（SMB 或 WebDAV）上的视频读进来，自动刮削元数据与海报，用 Jetpack Compose TV 摆出海报墙与详情页，再由 Media3 / ExoPlayer 播放。数据全部留在本机和你自己的 NAS 上，刮削时只把片名这类文本发给数据源，不上传任何视频文件。

## 当前版本

- **2.2.10-webdav**（versionCode 115）
- 交付文件：
  - `ElevenTV-2.2.10-webdav-debug.apk` — 可安装的 debug 包（`-debug` 后缀由构建自动追加，用于和同号 release 包区分）
  - `ElevenTV-2.0-src-2.2.10.zip` — 完整源码与构建配置（不含审查记录）

> 每次升版都要同步更新本文件的版本号、交付文件名与新增功能，别让 README 落到代码后面。

## 功能

### 2.2.10（本版改动）

本版把**数据层最后一批面向用户的提示**搬进三语资源，也就是 2.2.8 与 2.2.9 两版都记在「仍待迁移 / 已知遗留」里的那一批：扫描与刮削的进度和结果、未命中清单、网络诊断、备份与恢复、SMB / WebDAV 的连接错误、播放器数据源异常。到这一版，界面上不会再出现「中文界面夹一条英文技术串」或反过来。

**做法：文案变成「资源键 + 参数」，由界面层渲染**

新增 `data/model/AppText.kt`：`Of(id, args)` / `Count(id, count, args)` / `Raw(text)` / `Join(parts, separator)`。数据层只说「哪条文案、什么参数」，`ui/TextIds.kt` 把 143 个 `TextId` 映射到资源，映射写成**穷尽** `when`——新增文案忘了给资源，编译期就报错。

- **为什么不直接在数据层拼字符串**：拼好的成品串一旦存进 `JobState`，用户切了界面语言之后，那条「扫描完成：338 部」会一直卡在旧语言上，直到下次扫描。现在 `JobState.message / error` 的类型是 `AppText`，切语言只是重组，正在显示的任务条跟着换。
- **为什么用枚举而不是 `@StringRes Int`**：数据层引用 `R` 会让数据层反向依赖 UI（`ui/KindLabels.kt` 里对 `labelRes` 的处理就是这个理由）。枚举留在数据层、资源映射留在 UI，两边各自干净。
- **参数可以嵌套**：「详情拉取失败（%1$s）：%2$s」的第二段本身也是一条结构化文案（429 / 401 / 连不上），渲染时先递归解开再交给资源格式化，不会出现「外层换语言、内层还是中文」。

**逐项改动**

- **扫描 / 刮削状态**（`LocalRepository`）：16 条状态文案全部改成模板。完成信息里的「已刮削 N」「N 个目录读取失败」「N 个目录层级超限」「耗时 N 秒」是分段拼接，哪段没有就不出现；计数走 `plurals`，英文不会再出现「1 folders failed」。
- **未命中清单**（`Scraper` + 新增 `ScrapeFailure`）：失败原因从「拼好的中文串」变成 `sealed interface`——`NoTitle` / `RequestFailed(cause)` / `NotFound(query)` / `DetailFailed(title, cause)` / `NoPosterOrScore(title)`。类别是枚举（`FailureCategory`），任务栏聚合与清单排序都看类别，不再 `reason.startsWith("网络/凭证问题")`——那条判据切英文就失效，之前是靠中文前缀维持的。
- **网络诊断**（`ScrapeDiagnostics`）：`Item.name / detail` 也改成 `AppText`，整页（DNS / TMDB 探活 / 搜索 / 海报 CDN / 豆瓣 / fanart）随语言切换。
- **备份与恢复**（`BackupManager`）：`Export / Inspect / Restore` 三个结果里的 `reason` 全部结构化，内部失败改用 `BackupFailure(AppText)` 抛出，系统异常（磁盘满、权限）保留原文兜底。
- **SMB / WebDAV**（`SmbException` / `DavException`）：异常多带一个 `text: AppText?`，`message` 只留给日志（`PROPFIND 401 …` / `read failed: …`）。404 的自诊断提示（真实子目录、大小写修正建议、威联通共享授权）也结构化，目录名用「列表连接符」拼，英文下是逗号而不是顿号。
- **播放器错误页**（`PlayerState.rootMessage`）：先看异常链上有没有结构化文案，有就按当前语言渲染；没有才退回原来的「取最内层 message」。
- **详情页数据源名**：数据层存的是源的名字（`TMDB` / `豆瓣`），英文界面下「豆瓣」显示成 Douban，不用迁移已入库的数据。

**顺手清掉一处死代码**

`LocalRepository.homeRows()` 里还在产出「继续播放」那一行（`CardType.Wide`），但 2.2 定版把它升格成首页主视觉之后，首页已经把这行过滤掉了——算出来没人用，还因为 `homeRows` 以 `playback` 为 key，播放中每 15 秒就要对整库重跑一次排序。删掉这行与 `ROW_CONTINUE` 常量，行为不变。

**验证**

- 三语键集 **641 / 641 / 641** 逐个核对一致，每条文案的占位符（`%1$d` / `%2$s` 的位置与类型）三语全等——这条用脚本全量比过，不是抽查。
- 143 个 `TextId` 全部有映射、全部在代码里用到、无重复映射到同一条资源。
- 单测 **434 / 0 / 0 跳过**（2.2.9 为 427，本版新增 7 条）：`ScrapeFailureTest` 钉住「同类失败必同类、详情失败带片名与原因、无原因时有兜底」；`BackupManagerTest` 的三处断言从「匹配中文片段」改成「匹配文案键」，改措辞不会再误报。

**已知遗留（本版不动，理由写在这里）**

- `JsonStore` 里 `.corrupt` 文件的原因串（「文件为空（疑似断电截断）」）：只进日志与文件名，不显示给用户。
- `FilenameParser` / `Scanner` 的中文关键词与正则（「第 N 集」「杜比视界」「纪录片」等）：是**匹配用**的词表，翻译了反而匹配不上。
- `MediaKind.label` 等数据层展示名：刮削关键词与日志在用，界面一律走 `ui/KindLabels.kt` 的 `labelRes`。

### 2.2.9（本版改动）

本版是**缺陷修复版**，按《ElevenTV-2.2.8-源码审查报告》逐条落地：4 个 P0 全部修复（其中 1 个为部分修复，见「已知遗留」）、13 个 P1 全部修复、P2 取其中影响正确性、资源占用与共享可变状态的 10 条。用户可见的变化有两处（海报卡副标题与首页类型行标题随语言切换，见文末）。

**P0（会导致崩溃 / 数据回退 / 播放行为错误）**

- **合并后的条目 id 撞车导致海报墙整页崩溃**（`Scanner.kt`）：`mergeEntries` 的分组键带区分因子（电影带年份签名、剧集带 tmdbId），但合并后 id 用的是 `stableIdForMerge("merged|" + groupKeyOf(updated))`——`groupKeyOf` 走 `normalizeDisplayName`，把区分因子全抹掉了。《三体》国版(tmdb 111) / 美版(tmdb 222) 各两份拷贝时，两条合并结果算出同一个 id；`indexEntriesById` 静默丢后一条，`LazyColumn(key = { it.id })` 直接抛 `Key "..." was already used`。现在 id 由**分组键**派生，与分组判同的口径永远一致（同组必同 id、异组必异 id）。
- **一次瞬时 IO 错误就把用户数据回退到几小时前**（`JsonStore.kt`）：原来 `runCatching { file.readText() }.getOrNull()` 把「读盘抛异常」和「读到空内容」压成同一个 `null`，接着 `quarantine()` 用 `renameTo` 把**唯一的好文件**挪走，再用 `.bak` 顶上去并原子回写。存储抖动、EBUSY、外置存储掉线都等于「服务器配置 / 播放记录 / 刮削结果静默回退」，用户只看到「库变小了」。现在读失败**一个字节都不动磁盘**，只返回 fallback 等下次读成功；只有「确实读到了但内容为空/解析不了」才算损坏。
- **SMB 断线被当成「播完」，自动跳下一集**（`SmbDataSource.kt`）：已知总长、`bytesRemaining > 0` 时，连续读到 0 字节会走 `eof()`，而 `eof()` 返回 `C.RESULT_END_OF_INPUT`——对 ExoPlayer 那是「流正常结束」：`STATE_ENDED` → 落盘进度（过 95% 就标记已看）→ 自动连播。NAS 抖动时表现为「看到一半自己跳下一集，上一集还显示已看完」。现在如实抛 `DataSourceException(ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)`，先 `pool.invalidate` 作废这条连接，交给 `onPlayerError` 的重试逻辑。
- **WebDAV 请求不可取消**（`DavHttp.kt`）：**部分修复**，见下方「已知遗留」。

**P1（并发覆盖 / 状态错乱 / 越界写 / 资源泄漏）**

- **播放进度并发写互相覆盖**（`LocalRepository.kt`）：`saveProgress` 读了两次 `_playback.value`（先取 `watchedFiles`、再 `filterNot` 拼新列表），两次之间若有并发写就丢累积的「已看」；整体又是 `value = f(value)` 而不是 CAS。现在抽出纯函数 `playbackWithProgress` 交给 `_playback.update {}`，`saveTrackPref` 同样改 CAS。
- **服务器列表读-改-写无锁**（`LocalRepository.kt`）：`saveServer` / `deleteServer` / `markServersScanned` 三处同形状，扫描收尾打时间戳与用户「保存/删除服务器」可能同时发生，后写者整份覆盖前者——「刚加的 NAS 又没了」。新增 `serversMutex` 把整段（含落盘）串起来。
- **扫描「完成」时库还没落盘**（`LocalRepository.kt`）：`saveLibrary` / `savePlayback` / `saveTrackPrefs` 是 fire-and-forget，`scan()` 不等写盘就把状态置 Done。用户看到「扫描完成」立刻按 Home 杀进程，整表重建的库根本没写进磁盘。三处改为返回 `Job`，扫描收尾 `joinAll()`（代价几十毫秒）。
- **超深目录被计入「读取失败」**（`Scanner.kt`）：层级超过 `MAX_DEPTH` 的目录 `return listOf(path)` 被算进 `failedDirs`，后果是双重的——`failedDirs == 0` 是「写不写增量快照」的闸门，于是库深超过 8 层时**快照永远不写**（增量扫描形同关闭，每次全量）；同时任务栏**永远**报「N 个目录读取失败，结果可能不完整」，真故障被噪声盖住。现在拆成 `skippedDeepDirs`：文案照样说、上一轮条目照样保留，但不阻止快照落盘。
- **备份恢复可越界写**（`BackupManager.kt`）：`restore` 是 `File(dataDir, name)` 直接拼路径，manifest 里一个 `"../../evil.json"` 就能写到数据目录之外。新增 `validateNames` 三道闸：必须在 `DATA_FILES` 白名单、名字不许含分隔符与 `..`、`canonicalFile` 的父目录必须正好是数据目录本身。`inspect()` 预览阶段也先校验一遍，让用户在点「恢复」之前就看到包不对。
- **直播刷新状态被旧 Job 复位**（`LiveScreen.kt`）：`cancel()` 只是打标记，旧协程要到下一个挂起点才恢复并执行 `finally { refreshing = false }`；若它在新 Job 已置 `true` 之后才跑，转圈提前消失、旧 `stale` / `fetchError` 还会盖掉新结果。改为按 **Job 身份**判归属：`refreshJob === coroutineContext[Job]` 才允许写状态。
- **缓冲计时用墙钟**（`PlayerState.kt`）：`stallSince` 用 `System.currentTimeMillis()`，电视盒子 NTP 对时一跳就会把「缓冲了多久」算成负数（永不超时）或暴涨（立刻误报读取超时）。改用 `SystemClock.elapsedRealtime()`。同文件 `HttpIoStats` 早就踩过并修过同一个坑。
- **响应体上限检查发生在分配之后**（`DavHttp.kt`）：先 `resp.body?.bytes()` 整个读进内存、再判 `bytes.size > MAX_BODY_BYTES`，而那个常量的注释恰恰写着「不至于在低端盒子 OOM」。改为 `readBounded`：先看 `Content-Length`，再 `source.request(MAX + 1)` 按缓冲判定，全程不会因服务端谎报长度而无限吃内存。
- **`callTimeout` 过长**（`DavHttp.kt`）：从 `connect + read*4`（10s + 120s = **130 秒**）收到 `connect + read`（40 秒）。一个假活目录原来能把整次扫描按住两分多钟，`list()` 还会再重试一次。
- **`.corrupt` 现场文件只增不减**（`JsonStore.kt`）：每次损坏留一份，几 MB 的 JSON 攒上几十份，在 8GB 的盒子上是实打实的空间泄漏。现在只保留最近 3 份（时间戳定长，按名字倒序即按时间倒序）。`delete()` 同时清掉 `.bak`，不再留孤儿备份。
- **SMB 重连的句柄泄漏**（`SmbDataSource.kt`）：`read()` 侧 `reattach()` 新开的句柄在落库前不判 `close()` 是否已经跑过，竞态下这个新句柄再无引用——`openHandles` 计数不归零 → 连接被池判 busy → **永不回收**，NAS 侧看到常驻会话。新增 `@Volatile closed` 标记，`close()` 先立标记再关句柄。
- **`known.groupBy { it.parsed.year!! }`**（`Scanner.kt`）：`!!` 只在运行期兜底，编译期看不见 `known` 上的 filter 保证。改成 `mapNotNull` 把判空写进数据流，编译器能跟着收窄。
- **`autoScrapeAfterScan` 判据口径不一**（`LocalRepository.kt`）：用的是合并前的 `entries`，与「扫描完成：N 部」的 `mergedEntries` 是两个口径。统一成 `mergedEntries`。

**P2（重复计算 / 无谓分配 / 共享可变状态，取 10 条）**

- `FilenameParser` 的 5 条正则（年份 / 分辨率 / SxxExx / EP 标记 / 裸数字）从函数体提到文件级常量——`episodeNumbersInName` 被 `numericEpisodeDirs` 对**每个文件**调一次，5000 文件的库就是 2.5 万次正则编译（约 0.3–1.2 秒纯浪费）。
- `SmbClient` 目录排序的 `compareBy({ it.name.lowercase() })` 改成 `thenBy(String.CASE_INSENSITIVE_ORDER)`——selector 在每次比较时都调用，1000 项的目录约 1 万次 `lowercase()`（每次一个新字符串）。
- `Mappers.badgeList()` 加记忆化：以 `(id, 文件数, 文件名+quality 哈希, tags, effectiveKind)` 为 key 缓存结果（key 覆盖了 `computeBadgeList` 的全部输入），超过上限整表清空。
- `App.kt` 的 `browseItems` / `collectionMovies` / `collectionSeries` / `franchiseDetailItems` 四处改用已建的 `playbackByEntry` 索引，不再 `playback.firstOrNull { it.entryId == entry.id }`——500 条目 × 300 条记录 = 每次切页 15 万次比较，而且跑在主线程的组合阶段。
- `LibraryFilters` 的 `Collator.getInstance(Locale.CHINA)` 改 `ThreadLocal` 复用：每次改筛选条件都要装载一次中文排序规则表。用 ThreadLocal 而不是单例是因为 `Collator` 不是线程安全的。
- `WebDavStorage` 的 `SimpleDateFormat` 同样改 `ThreadLocal` 复用（原来每个响应头都要新建 3 个 formatter）。
- `SecretBox` 修 `enc1:` 前缀的边界：`seal` 对「本身以 `enc1:` 开头的明文」原样返回，读回时却被当密文解，Base64 解不开就判「Keystore 被重置」——密码永久丢失。现在多一道判据：有前缀但明显不是合法密文（Base64 解不开，或长度不够 IV + GCM tag）时按明文返回。
- `ScrapeSources` / `Scraper` 的 `lastErrorText` 从「共享可变字段 + 事后读」改成 `TmdbOutcome` / `DetailOutcome` 随返回值带出：并发刮削时 A 的请求会把 B 读到的错误原因覆盖掉，诊断文案指向错误的片子。
- `SearchMatcher.charInitial` 删掉 `isLetterOrDigit` 分支——两个分支返回的是同一个 `ch.toString()`，纯死代码。
- `Scanner` 按年分簇改为单次遍历（`mapNotNull` + `groupBy`），并把 `!!` 换成编译期可收窄的写法。

**本版另外顺手做完的一块（属 2.2.8「仍待迁移」清单）**

`MetaItem` 从 `ui/HomeFeed.kt` 下沉到 `data/model/MetaItem.kt`（数据层也要产出它了，留在 ui 包里会形成 data → ui 的反向依赖），新增 `MetaItem.Season`；`Mappers.subtitleText(): String` 改为 `subtitleMeta(): List<MetaItem>`，海报卡副标题不再由数据层拼中文。配套新增 3 条资源键（`meta_season_fmt` / `meta_seasons_episodes_fmt` / `meta_season_episodes_fmt`）三语齐备。**这是本版第一处用户可见变化**：英文 / 繁中界面下，海报卡副标题从「2024 · 166 分钟」「共 2 季 · 12 集」变成 `2024 · 166 min`、`2 seasons · 12 episodes`。

**第二处用户可见变化——首页类型行标题本地化**：`Row` 新增 `val kind: MediaKind? = null`，类型行由 `LocalRepository` 带上对应 `MediaKind`（「最近添加」与横版「继续播放」行为 null）；`HomeScreen` 对 `kind != null` 的行按 `stringResource(kind.labelRes)` 重取资源、替换 `row.title` 后再传给 `TvRowSection`（`data/repo/LocalRepository.kt` 的 `Row(title = ...)` 构造处补 `kind = kind`）。此前数据层 `Row.title` 取自中文 `MediaKind.label`，切英文 / 繁中后「电影 / 剧集 / 综艺 / 动画」行标题仍不跟换，现在跟随 `MediaKind.labelRes` 同步切换。

**验证**：`./gradlew clean :app:compileDebugKotlin :app:testDebugUnitTest :app:assembleDebug` 全绿，单测 **427 / 0 / 0 跳过**（2.2.8 为 411，本版新增 16 条回归用例，均能在旧代码上复现失败）：

- `ScannerMergeTest` +3：同名不同 tmdbId 两部剧各带两份拷贝合并后 id 互不相同；同名同年份不同拷贝的电影合并后 id 与其他电影不同；合并后 id 稳定（同一批输入重复调用结果一致）。
- `JsonStoreTest`（新建，5 条）：读盘抛异常时保留主文件、不产生 `.corrupt`、返回 fallback；读盘抛异常时不会用旧 `.bak` 覆盖主文件；正常读取照旧；文件不存在时返回 fallback 且不创建文件；`delete` 一并删掉 `.bak`。
- `PlaybackProgressTest`（新建，6 条）：并发写入不同条目的进度后一条都不丢；同一条目重复写入只留最新一条；`watchedFiles` 在同一份快照里累积、换集不丢上一集；其它条目的记录不受影响；位置超出时长时按时长截断；时长为 0 时仍保存位置但不算进度。
- `BackupManagerTest` +2：manifest 里带 `../` 的条目被拒绝；未知条目名被拒绝。

**已知遗留（本版未修，已在代码里注明原因）**

- **WebDAV 请求仍是阻塞 `execute()`**（`DavHttp.exchange`）：协程取消中断不了它。正确解法是 `enqueue + suspendCancellableCoroutine + invokeOnCancellation { call.cancel() }`，但那会把 `exchange` 变成 `suspend`，顺着 `RemoteStorage.list` → `SmbStorage.list` → `Scanner.walk/walkRoots` 一路传染，而 `Scanner` 的遍历跑在 `SmbPool.with { }` 这个**阻塞 + synchronized** 的回调里（`SmbDataSource` 也从 ExoPlayer 的阻塞回调里调它）。要么把连接池整个改成挂起，要么给 SMB 另开一条挂起通道——那是重构而不是修 bug。已做的收敛是 `callTimeout` 降到 40s（见上），「停止扫描」最坏等待从两分多钟降到几十秒；残留风险是取消后仍会占住一个 IO 线程直到本次请求自己结束（上限 40s，`list()` 重试则最坏 80s）。
- **数据层面向用户的提示文案仍硬编码中文**（`LocalRepository` / `SmbClient` / `WebDavStorage` / `BackupManager` / `Diagnostics`），即 2.2.8 里记的「下一批」。本版是缺陷修复版，未扩大改动面。

### 2.2.8

- **导航菜单进资源**：`NavItem` 由 `label: String` 改成 `labelRes: Int`，九个菜单项（首页 / 电影 / 剧集 / 动漫 / 综艺 / 系列 / 直播 / 搜索 / 设置）随界面语言切换。`DefaultNavItems` 是顶层 val，没法在定义处调 `stringResource`，所以只存资源 id、由 `NavTab` 解析。
- **首页主视觉元信息不再由纯函数产语言**：新增 `sealed interface MetaItem`（`Text` / `Kind` / `Minutes` / `Seasons` / `Episodes`），`HomeFeed.metaOf` 只返回「有哪些项、数值多少」，`HeroBanner` 按资源拼成「2023 · 剧集 · 共 2 季」。此前 `metaOf` 直接读数据层中文 `MediaKind.label` 并写死「N 分钟 / 共 N 季」，切英文后主视觉仍是中文。
- **海报与主视觉角标**：`动漫` / `杜比视界` 走资源，`4K` / `HDR` / `DV` 保持行业写法；「已观看」、集卡「第 N 集 / 特别篇」同步迁移。
- **技术信息面板（`TechFacts`）**：`TechFact` 改为 `labelRes`，标签（文件 / 合计大小 / 单集时长 / 容器 / 画质 / 编码 / 媒体来源）全部进资源；数量与时长用 `TechStrings` 接口注入——运行期由 `Resources` 实现，JVM 单测传纯 Kotlin 中文实现，不必引 Robolectric。`DetailScreen` 从 `LocalResources` 取，切语言面板跟着变。
- **相对时间（`TimeAgo`）**：同样抽 `RelativeTimeStrings`，「刚刚 / N 分钟前 / N 小时前 / N 天前 / N 个月前」三语化，服务器卡片的「上次扫描」跟着切换。
- **播放器**：OSD 动作名（`OsdAction` 改 `labelRes`，播放/暂停按状态取）、状态面板 12 项标签（分辨率 / 视频编码 / 帧率 / 码率 / 音频 / 动态范围 / 解码方式 / 倍速 / 数据源 / 缓冲）、解码档位名（新增 `Decoder.labelRes`）、播放失败页、OSD 提示行、音轨与字幕面板（含「没有可选音轨」「没有内嵌字幕」及其说明）、toast（「音轨：X」「字幕：X」）、读取超时与三类播放错误、SMB 预读与 WebDAV 直连来源行。
- **外挂字幕标签**：`matchExternalSubtitles` 增加 `externalLabel` 参数（默认简中「外挂·X」），播放器传资源版——纯函数不持有 Context，所以用函数参数注入。
- **直播播放**：「正在连接直播流…」「直播信号中断」与三类失败原因三语化。
- **退出确认与诊断**：`退出 ElevenTV？` 弹窗、刮削失败诊断里的「（本轮未记录原因）」「（根目录/散放）」走资源。
- **启动画面按键提示**：`DEFAULT_HINTS`（OK 选择 / ←→ 浏览 / ↑↓ 切换 / ↩ 返回）改为在组合里按资源取。
- **IO 统计浮层**：`SmbIoStats` / `HttpIoStats` 的 `summary()` 原先写死「本次已读 X MB / N 次（均 X KB/次），首包 Xms」「本次读取 0 字节…」，叠加在播放画面上，英文界面会夹中文。改为接收 `Resources`、文案走 5 条新资源键（`player_io_read_fmt` / `player_io_reconnect_fmt` / `player_io_zero_smb_fmt` / `player_io_last_error_fmt` / `player_io_zero_http_fmt`），三语齐备。

> 两处「看起来是硬编码中文、实际不该翻译」的地方已确认保留：`SubtitleLanguage` / `ExternalSubtitle` 里的「繁体 / 简中 / 国语」等是**字幕文件名与语言标签的匹配关键词**，翻译了反而匹配不上；`PlayerState` / `UiSound` / `SplashSound` 里剩余中文全在 `Log.*` 里，属开发者日志。

**验证**：编译通过、单测 **411 / 0**（`TechFactsTest`、`HomeFeedTest`、`TimeAgoTest` 已按新接口改写，断言仍是同一批行为）。模拟器 `Television_4K` 上简中 / 繁中 / 英文抽查首页主视觉、海报角标、详情技术面板、播放器状态面板、OSD 七按钮与 IO 统计浮层。

> 仍待迁移（下一批）：数据层真正露给用户的提示——SMB「无法连接到 …」、WebDAV 状态码说明、扫描/刮削/备份的结果文案（`LocalRepository` / `SmbClient` / `WebDavStorage` / `BackupManager` / `Diagnostics`）。

### 2.2.7（本版改动）

- **详情页 / 直播页 / 添加 NAS 引导页文案全部进 String Resources**：三页 103 处硬编码中文清零，新增 88 条 `string` + 2 组 `plurals`，简中（默认兼回退）/ 繁中 / 英文键集 **380/380/380** 逐个核对一致。覆盖详情页的「第 N 季 / 共 N 集 / 库里 N 集 / 特别篇 / 未刮削 / 匹配已锁定 / 解除匹配锁定」、直播页四类空状态与状态行（「共 N 台 · 无信号 N · 探测 N/M · 可能过期」）、引导页整张表单的标签与占位。
- **数量改走 `plurals`**：文件清单原先写死单复数，英文会显示「1 files recognized」，现在是 `1 file / 2 files`；选集行的「共 N 集」同样处理（英文 `1 episode / 2 episodes`）。中文两条都只有 `other`。
- **直播左栏宽度按文案实测**：栏宽原写死 104dp，正好放两个汉字；英文 `Favorites / Domestic / Worldwide` 会被裁成「Fa…」。改用 `TextMeasurer` 量最宽一项定宽（下限仍 104dp），切语言自动适配——中文下宽度与原来一致，英文下自动放宽。
- **英文用词统一**：`common_domestic` 英文由「China」改「Domestic」，与 `Worldwide` 成对（它同时用于设置页「归入栏目」）；直播收藏空状态说明里的「Global」同步改成「Worldwide」。
- **协议选择器（`ProtocolPicker`）提前迁移**：它直接出现在引导页第一步，「协议」「端口 445」「HTTP · 默认 5005」三处中文进资源；标签宽度由 `width(56.dp)` 改 `widthIn(min = 56.dp)`，否则英文 `Protocol` 被裁成「Proto…」。
- **引导页三条说明允许两行**：英文比中文长得多，`maxLines = 1` 会把「Pick a protocol (SMB / WebDAV), enter the address and path」裁掉后半句。
- **修两处既有问题**：`values-en` 里 `franchise_group_empty_title` 写成了 `&amp;quot;`（界面上会原样显示成 `&quot;`）；设置页服务器卡片的目录类型名还在读数据层中文 `MediaKind.label`，改走 `labelRes`。
- **枚举展示名继续收口**：新增 `IptvTab.labelRes`（收藏 / 国内 / 全球），直播左栏不再读数据层的 `IptvTab.label`。

**验证**（模拟器 `Television_4K`，API 36 / 3840×2160，三种语言分别冷启动）：详情页（电影 1 个文件 / 多季剧集 2 季 10 集）、直播页四类空状态、引导页第一步逐字核对；英文下左栏三个分类完整、`1 file · Source TMDB` 单数正确、`Protocol｜Port 445` 不截断。真机回归随下一版补（本版交付时电视已关机）。

> 仍是硬编码中文、留给后续批次：`TechFacts` 技术信息标签（文件大小 / 时长 / 容器 / 画质 / 媒体来源）、`PosterCard` 元信息（`2024 · 166 分钟`）、`NavBar` 菜单名、`HomeFeed` 主视觉元信息（`剧集 · 共 2 季`）、以及数据层错误提示（如 SMB 的「无法连接到 …」）。

### 2.2.6（本版改动）

- **五个列表页文案全部进 String Resources**：首页（含扫描进度页、悬浮任务条）、电影/剧集/动漫/综艺海报墙、搜索页、同标签合集页、系列页共 5 个页面、172 处硬编码中文清零，新增 85 条 `string` 三语齐备（简中默认兼回退 / 繁中 / 英文），键集逐个核对 292/292/292 一致。文件里连一个中文字符串都不剩，改用 `stringResource` 取值。
- **枚举展示名不再硬编码**：`MediaKind`（电影 / 剧集 / 动漫 / 综艺 / 纪录片）、`SortMode`、`TitleSort` 三个枚举的中文名原先在数据层与页面里各写一份，现在统一由 `ui/KindLabels.kt` 的 `labelRes` 提供。数据层的中文 `label` 保留（刮削关键词与日志在用它），界面一律走资源。
- **`FilterChipRow` / `TVChoiceDialog` 是「按显示文案取值」的 API**，所以迁移时先在 composable 里把文案取成 `List<String>`，点击时用 `indexOf` 映射回枚举——`onClick` 里调不了 `stringResource`。年份 / 年代改成「从文案里抠数字」（`Regex("\\d+")`），中文 `1980 年` 与英文 `1980` / `1980s` 都能还原，不再靠 `removeSuffix(" 年")`。
- **修掉「就地切到繁体不生效」**：`LocaleHelper.localizedResources` 原来只写 `config.setLocale(locale)`，`mLocale` 变了但 `localeList` 里还残留旧语言，`createConfigurationContext` 匹配资源时按 `localeList` 走，于是界面语言摘要已显示「繁體中文」、页面文案却还是简体。现在用 `setLocales(LocaleList(locale))` + `setLayoutDirection`，并从 `applicationContext` 派生 config（Activity 的 resources 已被 `attachBaseContext` 覆盖成上次的语言，从它复制会把旧语言带进来）。真机复验：简中 ⇄ 繁中 ⇄ 英文三向就地切换都当场生效，进程 pid 不变。
- **扫描条数口径统一**：「扫描完成：N 部」原来报的是 `mergeEntries()` **之前**的条数（349），而界面「已识别条目」是合并后的 `library.entries.size`（338），看着像扫描丢了片子。现在两处都取合并后的稳定数。

### 2.2.5（本版改动）

- **设置页拆成「分类首页 + 七个二级页」**：原来 1528 行的单页滚动列表（所有开关、服务器、刮削、备份、关于挤在一起）按规范 3.6 重做成首页 7 张分类卡 —— 播放设置 / 媒体库 / 网络与存储 / 直播 (IPTV) / 外观与语言 / 数据备份与恢复 / 关于 ElevenTV。每张卡带图标、名称和一行实时摘要（`解码：自动`、`338 部 · 已刮削 338`、`1 台服务器`、`6 个自定义源`、`简体中文`、`导出与恢复本机数据`、`版本 2.2.5-webdav-debug`），两行四列一屏看全；点进去才是二级页，高级项（三个 API Key、诊断、图片反代、未命中清单、备份份数）全部下探，首页不再需要滚。`SettingsScreen.kt` 从 1528 行降到约 230 行，其余拆到 `ui/screens/settings/` 下七个 `*Settings.kt` + `SettingsScaffold` / `SettingsCommon` / `SettingsFocus` / `SettingsSections`。
- **设置页文案全部进 String Resources**：本页 209 条 `string` + 4 条 `plurals`（`%1$d 部`、`已刮削 %1$d`、`%1$d 台服务器`、`%1$d 个自定义源`）三语齐备（简中默认兼回退 / 繁中 / 英文），键集逐个核对一致。英文摘要特意缩短（`Export & restore`、`v%1$s`），卡片标题允许两行 —— `Appearance & Language` 一行放不下。枚举连接符（`、` / `；` / `：`）也进了资源，英文下自动换成分隔符，不再硬编码中文标点。
- **二级页的返回与焦点**：每个二级页顶部固定「‹ 返回 + 页名」，返回键只退一级、焦点**精确落回刚才进去的那张卡**（不是落到第一张）。二级页**不挂顶部菜单**——挂了之后返回键会命中 `showNav && !home → GoHome`，一下掉到首页。焦点丢失的两处根源都治了：settings 的 `StateFlow` 一变整树重组会丢焦点，用 `SettingsFocusState`（key → requester 注册表 + `lastKey`）在重组和弹窗关闭后还给原控件。
- **`SettingsScaffold` 的头部必须固定在列表外**：页头放进 `LazyColumn` 第一项时，焦点落到靠下的按钮会触发 `bringIntoView` 把整页下滚，「返回」和页名一起滚出视口（真机截图复现）。现在 `Column { Row(返回+页名); LazyColumn(weight(1f)) }`，页头永在。初始焦点也落在「返回」上，逐帧重试 4~8 次兜住首帧还没挂上的 `FocusRequester`。
- **分类卡在浅色下的焦点表达**：深色提亮用 `C.Ink3`，浅色下白卡无法更亮、改用 `C.SelectedTint`——否则看起来像凹陷/按下。选中的 `ChoiceRow` chip 底色是 `C.Text1`，原来的白焦点环同色等于看不见，改成 `ring = C.Ink0`。整卡没有可聚焦控件的（关于页）给整卡挂 `focusRing(onClick = null)`，否则按↓会直接跳过它、下半截永远滚不进视野。
- **服务器条目**：地址行允许两行（WebDAV 的 `baseUrl` 加上各根目录与类型，单行必把 `/TV…` 这类关键信息吃掉）；启用 / 停用、测试、编辑、删除四键同排，停用后图标转灰、按钮变「启用」。停用状态确实写进 `servers.json`（真机复验 true→false→true 全程落盘）。
- **`ChoiceRow` / `SubtitlePreview` 组件化**：字幕预览的样例台词不再硬编码在组件里（改由调用方传 `lines`，三语各一份），`ChoiceRow` 同时被解码档位、字幕字号、底衬、界面语言四处复用。

### 2.2.4（本版改动）

- **界面语言体系（按规范，Android String Resources，基建先行）**：UI 文案走标准资源——`values/strings.xml`（简中，默认兼回退）+ `values-zh-rTW/`（繁中）+ `values-en/`（英文）三套。`AppSettings.uiLanguage`（`auto` / `zh` / `zh-TW` / `en`，默认 `auto`）驱动 locale 覆盖：`LocaleHelper` 在 `Application` 与两个 `Activity` 的 `attachBaseContext` 里同步读 `settings.json` 的 `uiLanguage`（早于 repository.init，直接读盘、几 KB 不到 1ms，任何读不出都回退 `auto` 不拖累启动），把 locale 覆盖成目标语言；选 `zh-TW` 用 `Locale("zh","TW")`（region 限定符，才能命中 `values-zh-rTW` 目录，`Locale.TRADITIONAL_CHINESE` 是 `zh-Hant` 脚本限定符、资源匹配走不到 -rTW）。切语言走「落盘 `uiLanguage` → 就地换 `LocalResources`」：`AppRoot` 根部把当前语言对应的 `Resources` 提供出去，`stringResource` 读的就是它，重组即换文案，**不重建 Activity**（`attachBaseContext` 只负责冷启动）。
- **设置页「外观」卡新增界面语言选择**：`ChoiceRow`（跟随系统 / 简体中文 / 繁体中文 / English 四档），这张卡的标题与选项标签读的是 `stringResource`——切到英文/繁中就当场变，连这张卡自身的文字都跟着换，是本版语言体系的「活样本」。`LocaleHelper.parseUiLanguage` 是纯函数（喂 JSON 串即可），配 9 条单测钉住「正常值 / 缺字段 / 空文件 / 损坏 / 非 primitive / 空白值全部回退 auto、绝不抛异常」。
- **UI 语言与媒体语言分离**：`uiLanguage` 只驱动 UI 文案；刮削（`scrape*` 那组字段、TMDB/豆瓣标题与简介语言）读另一组配置，切 UI 语言不改已入库的海报与简介。本版本只落地基建 + 外观卡文案，**其余页面文案（`ui/screens`、`ui/player`、`ui/components` 及数据层提示）的逐处迁移放到后续版本**，保证每版小步可回归。
- **切语言就地生效，不重建 Activity（修）**：先是 `Context.findActivity()` 写成了「一直剥壳到最内层再判」，剥到底是 `Application`、永远返回 `null`，`recreate()` 从未被调用（表现为「切了没反应、只有重启才生效」）；改成边剥边判后能生效了，但代价暴露出来——`recreate()` 会重建整棵 Compose 树，`AppRoot` 的页面栈是 `remember` 而非 `rememberSaveable`，于是**切完直接弹回首页**，首页预览的 `ExoPlayer` 还要 release→init 重来一遍，画面黑一下（logcat 里就是 `ExoPlayerImpl: Release` → `BufferQueueProducer disconnect` → `ExoPlayerImpl: Init` 三连）。现在改为**就地切换**：`AppRoot` 根部把当前语言对应的 `Resources` 提供给 `LocalResources`（`stringResource` 内部读的就是它），`settings.uiLanguage` 一变只需重组，字符串立刻换语言——不重建 Activity、不丢页面栈、不重启预览。`attachBaseContext` 仍保留，负责冷启动时的默认 locale。
- **主视觉左右翻页有音效（修）**：主视觉的左右键只换索引，焦点节点还是同一个播放按钮，`focusRing` 的焦点变化回调不会触发，所以一直静音。现在翻页时主动播一声焦点音效（跟随「界面音效」开关，播放器内仍静音）。
- **字幕字号档位重排**：去掉「巨大」（新基准下接近 50sp，两行就吃掉小半个画面）；基准从 17sp/20sp 提到 **19sp/22sp**，各档实际大小统一为「旧档 + 2sp」——小 ≈16.5sp / 标准 19sp / 大 ≈23.2sp / 特大 ≈27.6sp / 超大 ≈35.9sp。老配置存的旧倍数（0.85/1.25/1.5/2.0/2.6）按最近档显示，不会出现「一档都没选中」。
- **海报角标与评分配色统一到新 UI**：HDR / 杜比视界不再贴旧版矢量字标（`ic_badge_hdr` / `ic_badge_dolby_vision` 已删），改成与主视觉一致的文字角标（`4K` 实心主色、`HDR` / `DV` 压深底白字）；评分不再是旧版固定金色，改用主题主色的恒亮版 `Media.Brand`，详情页的心形与分数同步跟随主题主色。主视觉上杜比视界的角标也从「警告金」改回中性色——规范里 Warning 是警告语义，杜比视界不是警告。

### 2.2.3（本版改动）

- **AV1 软解（dav1d 扩展）**：AV1 走 Media3 官方的 `decoder_av1` 扩展——1.11.1 里这套封装的就是 dav1d（`dav1d_jni.cc`，libgav1 在更早版本已弃用）。dav1d 交叉编译成 `armeabi-v7a` 静态库，再与官方 JNI 编成 `libdav1dJNI.so`，连同四个 Java 解码器类一起打进包；播放器的扩展渲染模式从「关闭」改为「优先扩展」，AV1 走软解，其它格式照旧硬解。8-bit AV1 可解；10-bit / 4K AV1 在这台机器上解得出但显示不出来（gralloc 不支持 P010 硬件缓冲、4K 软解也算力不够），属于硬件天花板，不是软件能绕的。
- **详情页技术信息重做**：不再是卡片，改成一排横向信息（放不下自动折行），标题字号降到卡片标题一档；新增「编码」一项，从文件名识别 HEVC / H.265、H.264 / AVC、AV1、VP9，文件名没写就整项不显示（不拿扩展名猜）；下方列出每个真实文件的实际路径与文件名。
- **电影详情页不再有选集宽幅卡**：电影只有一个文件，那张 16:9 剧照卡只是把头部「播放」按钮换个样子重复一遍、还占半屏。现在电影简介往下直接是参演与技术信息，唯一的播放入口是头部的按钮；剧集的选集行、季标签、按↓跳到最近播放那集全部照旧。
- **季简介去重**：刮削源常把整剧简介原样填进每一季的季简介，两段内容相同时只显示一遍（判定忽略换行与空格差异，真写了不同内容才显示），规则在纯函数 `DetailText` 里，配 6 条单测。
- **弹窗**：所有标准弹窗的按钮焦点环不再被滚动容器裁掉一圈（内容区留出光晕宽度）；标题与说明的间距收紧，说明文字与标题左对齐，并与按钮之间留出一档空隙。
- **主视觉浅色表现**：浅色主题下遮罩跟随主题（白雾）、文字转深色，左边缘与底边落成纯页底色——既不出现白雾把海报盖死，也没有底边接缝；深色主题保持影院感不变。
- **网络存储条目配色**：条目背景按主题取「比外层卡片亮一档」（浅色下就是白色），不再出现卡片中间凹进去一块的观感。
- **扫描 / 刮削完成提示带耗时**：完成信息末尾追加「耗时 N 秒」。
- **直播左栏收窄**：分类栏从 196dp 收到 104dp，两个字的分类名不再占一大块留白。

### 界面与视觉（2.2.0 起）

- 全套视觉按《ElevenTV-Cinema 2.2 UI 规范》重做：主色统一成青绿 `#62D7D0`，13 个颜色令牌（页底 / 表面 / 浮层 / 三级字色 / 语义三色 / 描边 / 焦点）在深色与浅色两套里成对定义。浅色不是把深色反相，而是同色相压深到能过 WCAG AA 的一档（正文 15.3:1、次要 6.5:1、辅助 4.8:1、主色上文字 5.3:1），45 组对比度由单测守着。
- 字阶收敛成六档：主视觉标题 36 / 页面标题 30 / 区块标题 22 / 卡片标题 16 / 正文 14 / 辅助 12，按 1.35 上下浮动，不再出现 17、19、21 这种挨着却分不清主次的字号；分类、搜索、系列这些整页的页名也统一到 30，不再是各自手填的 41。播放器字幕单独一档（2.2.4 从 17/20 提到 19/22），不跟着标题放大。
- 焦点视觉统一成一套：0.75dp 内描边 + 1.25dp 品牌光晕，合计 2dp；卡片与按钮放大 1.06（规范区间 1.05–1.08）。主色底按钮的内环换成页底色——`#73E5DC` 压在 `#62D7D0` 上只有 1.1:1，看不见。焦点环放大后会超出卡片边界，横向列表给首尾卡留了 9dp 溢出空间，不会被视口裁掉。
- 顶部菜单重做：间距从 24dp 收到 16dp，九项在 960dp 宽度下占约 770dp，仍留出余量。2.2.1 把焦点表达从「圆圈描边 + 下划线」换成**胶囊色块**：当前页是青绿块配深色字，焦点落到别的标签时是 85% 不透明的白块（纯白在深底上发惨），两者同时成立以「已选中」为准，点完立刻变绿，不用等焦点移开。
- 焦点落点抽成了纯函数 `HomeFocusRules`（`ui/HomeFocusRules.kt`）：菜单↓落哪、首行↑落哪、翻页怎么回绕、返回后要不要滚回顶部，全部可单测，24 条用例钉住。UI 层只剩一个执行器负责「请求焦点 + 按需滚顶」。
- 应用图标与启动页底色换成青绿渐变（`#0E6F6A → #62D7D0`，启动底 `#06222A`）。图片位图 `banner.png` 不动。
- 深浅色主题继续保留（设置页手动切），播放器与详情页仍固定深色：这两块内容压在画面上，浅底会把 4K 画面糊成灰雾。

### 首页（2.2.1）

- **主视觉（Hero）**：满宽 360dp、底角 16dp 圆角、底部渐到页底色。内容是**「继续观看」的轮播**：最近播过的 6 条，按播放时间倒序，左右循环翻页，右下角圆点指示当前第几张。没有在看的片子时整块不出，不会拿海报拉伸或占位图假扮主视觉。
- 主视觉只有一个「播放 / 继续观看 E3」大按钮，不设「详情」——首页要的是最短起播路径，想看详情走下面的海报行。
- 主视觉的文字块三段固定高度：标题两行（86dp）、元信息一行（22dp，没有就留白）、简介两行（44dp）。三条片子各自缺的项不一样，用固定高度让标题、元信息、简介和按钮在每次翻页时都落在同一批坐标上，不会跳。按钮贴底的原因也在这里，它是三段里唯一本来就固定的一项。
- **最近添加**行是跨类型的入库时间倒序（12 条），数据从真实媒体库推导，空库时整行不出现。首页不再单独摆「继续观看」行，它已经升格成主视觉，重复摆一遍是浪费一屏。
- 首页第一次打开时焦点直接落在主视觉的主按钮上；主视觉按↑回顶部菜单，第一行内容按↑回主按钮，回的是你刚才停的那一张，不是跳回第一张。
- 扫描 / 刮削进行中时，状态是一条悬浮在右上角的胶囊，不压主视觉、也不占位把内容顶下去。
- 行的横向位置按行 id 记在内存里，页面切走再回来仍停在原处；从详情页返回时先滚到原卡所在的行再聚焦。同一部片常同时出现在「最近添加」和它的类型行，返回焦点会带上「点开时在哪一行」，退回来落在原来那一行，不会被最近添加抢走。
- 空库、扫描中、扫描失败三种状态各有自己的整页反馈，文案按规范口径（「还没有媒体内容」+ 引导添加来源），失败时把具体读不动的目录路径列出来。

### 媒体库

- 扫描 SMB 与 WebDAV 两种协议的局域网共享，解析文件名与目录结构，去重后入库。WebDAV 用 `PROPFIND Depth:1` 逐层列举，连接被服务端回收时会自动换一条新的重试，不会因为一根半死的连接丢掉整个目录（2.1.92 实测：335 条目、346 个文件的整库扫描从 356 秒降到约 100 秒）。
- **增量扫描（2.1.100，默认开）**：每次扫描把每个目录的「指纹」（该目录直接文件 + 子目录名/mtime 的摘要）存进 `scan_snapshot.json`。下次扫描时，某目录指纹没变、且整棵子树的子目录 mtime 都可信（>0）就**整棵子树原样回放、一层都不再列目录**——库里没加新片时几乎零网络、秒级完成。三个安全兜底保证不漏扫：① 子目录 mtime 拿不到（个别服务器恒为 0）的目录不跳、照旧全量走；② 用户改了视频扩展名或最小体积设置（指纹签名对不上）整份快照作废、全量扫；③ 本次有目录读取失败时**不写新快照**（残缺结果不能当基准）。设置页「扫描规则」可一键关掉，退回每次全量遍历。
- 支持同时配多台服务器，每台可设多个媒体根目录，并给每个目录指定类型（电影、剧集、动漫等），扫的时候按指定类型归类，目录名起得含糊也不用猜。
- 每台服务器可单独启用 / 停用，停用的不参与扫描。同一台 NAS 同时配了 SMB 和 WebDAV 两个条目时，建议只启用其中一个——否则同一集会被收两份，播放时走哪个协议也取决于服务器名的排序。全部停用时扫描会直接中止，不会把媒体库清空。
- 有目录读不动时（NAS 权限变更、瞬时断连），扫描会保留上次的结果并明说「N 个目录读取失败」，不再静默地少一批条目。2.1.99 起任务栏与首页会**列出具体是哪条路径**（形如「客厅NAS /TV/进击的巨人」），排查不用再翻 logcat。
- 安全姿态在界面里说得明明白白（2.1.99）：WebDAV 走 HTTP 基础认证，密码明文走局域网，设置页会提示「只在可信内网用、或改用 https」；本机 Keystore 不可用导致服务器密码只能明文落盘时，「网络存储」卡顶部也会标红提醒，不再是只有日志一行警告。
- 每台服务器可一键测试连通性，连通后顺带下载一段真实文件测出下载速度（MB/s），给你一个可量化的参考。

### 刮削

- 以 TMDB 为主、豆瓣兜底，补全标题、简介、评分、海报、背景图，以及演职员表。
- 支持中文标题优先。TMDB 图片 CDN 被阻断时，可切换到豆瓣海报或填一个图片反代前缀救活图片。
- 匹配错了可以在详情页从候选里手动重挑，挑完锁定这条，之后自动刮削不会再把它冲掉，想恢复点「解除匹配锁定」即可。
- 可单独开关海报、背景图、季简介、单集简介的抓取。
- 设置页有「未命中清单」，把刮不上的条目按失败原因聚起来，方便定位问题。
- **数据备份 / 恢复**：设置页「数据管理」可把媒体库、播放进度、服务器配置、设置、音轨偏好与直播收藏/缓存打成一份带 SHA-256 校验的 zip（放应用外部目录 `/storage/emulated/0/Android/data/com.eleventv.tv/files/backup/`）。导出前先把内存里的最新进度落盘；恢复时先验清单格式与每个文件的校验和，全过才写，并先留一份 `.preimport` 快照——中途失败逐文件回滚。恢复成功后会自动重载入内存媒体库、设置、进度，并清掉直播探测的进程内缓存（`live_probe.json` 那份失效台标记），界面立刻反映恢复后的数据。换电视或恢复出厂前用 `adb pull` 取走 zip，新机放回同一目录即可在设置页点恢复。注意：服务器密码在本机 Keystore 加密，换机后若解不开需重新填写。

### 浏览（2.2.2）

- 首页是主视觉加「最近添加」再加电影、剧集、动漫、综艺几行（见上文「首页」），海报上带 4K / HDR / DV 等角标。2.2.1 起行标题右侧不再有「查看全部」，分类入口统一走顶部菜单。
- 分类页按类型铺开海报墙，另有按类型、按演员的聚合页，以及一个「系列」页把哈利波特、复仇者联盟这类电影系列聚在一起。
- **海报墙（2.2.2）**：列数按可用宽度算，不写死 6 列。1080p 电视扣掉页边距是 864dp，按每张至少 130dp、间距 12dp 算刚好 6 列；窄屏盒子自动减列，宽屏最多加到 8 列。算法是纯函数 `PosterGrid`，有单测。
- **筛选与排序（2.2.2）**：筛选行常驻「全部 / 未观看 / 已观看 / 4K / HDR·DV」，年份与类型收进弹窗（类型能到七八个、年份横跨几十年，全摊开会把高频项挤走）。排序有添加时间、名称（中文按拼音）、评分三种。筛空时给专门的空态加一键「清除筛选」，不让人误以为库坏了。规则在纯函数 `LibraryFilters` 里，19 条单测。
- 菜单↓落筛选行第一项，不直接跳进海报；海报第一行按↑回筛选行，不会一路跳回顶部菜单。
- **详情页技术信息（2.2.2 起，2.2.3 重做）**：只列真实读到的——文件大小、时长、容器格式、画质、编码、媒体来源，横向一排排开，下方附实际文件路径。编码是从**文件名**识别出来的（HEVC / H.265 / x265、H.264 / AVC / x264、AV1、VP9），文件名没带标记就不显示；帧率、码率、HDR 具体格式、音频编码、声道在扫描阶段没有解析（Media3 只有播放时才拿得到 TrackInfo），所以一律不画，也不写「未知」占位。
- 系列内支持按剧情线排序，星战这种只在前几部带罗马数字编号的也能排得顺。
- 遥控器导航按「就近但不乱跳」来定：顶部菜单按↓固定落到内容区**第一张卡**（不按水平距离挑第 3 列）；内容第一行按↑回到**当前页对应的标签**（电影页就回「电影」，不是「搜索」「设置」）；焦点已在菜单上时按返回统一回首页。这几条落点决策抽成了纯函数 `FocusRules`，配单测守住——改焦点不再只靠真机截图肉眼验。
- 菜单↓的落点**按页面分流**：海报页落第一张卡；搜索页落**搜索框**（否则搜索框和筛选标签会被「↓到海报、↑回菜单」两头夹死，既搜不了也选不了标签）；设置页落**第一张卡的首按钮**（否则落点退回空间导航，下面的按钮和滚动都到不了）。输入框里按↓会收起键盘并把焦点交给下一行筛选 chip——TV 上输入法打开时方向键只在键盘区域内找焦点，必须用显式 requester 逃生。
- 顶部菜单多了个「搜索」入口：按分类、类型、年份筛选，按最新更新 / 最新上映 / 影片评分排序，还能按首字母搜片名。中文标题支持拼音首字母：每字取拼音首字母做子串匹配，比如《三体》是 `st`（san→s、ti→t），敲 `ST` 或 `S` 能搜到它。
- 详情页焦点按↓不再按水平距离乱跳（空间搜索常落到中间的某一集），而是直接滚到并选中**最近播放的那一集**，没播过就落第一集；选集行在首屏之外时会自动把页面滚到位再聚焦。

### 播放

- Media3 / ExoPlayer，硬解、软解可切换，自动模式先硬解失败再回落软解。
- 选集、音轨与字幕轨选择，每个视频文件记住你上次选的音轨和字幕，下次打开自动恢复。
- 倍速调节、进度续播、自动播放下一集、启动音效。看过 90% 的剧集与影片会打上「已观看」勾标，看过的集次是累积的——接着看下一集不会把上一集的标记冲掉；「从头重播」的门槛仍留在 95%，两者互不干扰（片尾字幕算看过，但不会在 91% 就把进度清零）。
- 播放中可查看状态面板：分辨率、编码、帧率、码率、音频、动态范围（DV / HDR / HLG / SDR）、解码方式、倍速、缓冲情况，以及**当前数据源**（`SMB · 1MB 预读` / `WebDAV · HTTP`）——同一台 NAS 两种协议都配了时，不用再猜走的哪条。
- SMB 走自研 `SmbDataSource`：1MB 自适应预读（NAS 只肯给 512KB 时自动降一档）+ 128MB 字节上限缓冲，专门治 4K remux 长片「隔一会儿转一次圈」。
- WebDAV 的流由 Media3 自带的 `HttpDataSource` 取，重连、退避、断点续传都不用自己维护。

### 直播（IPTV）

- 顶部菜单「直播」分收藏、国内、全球三栏；收藏落盘在本机，频道行右侧可随时加/取消。
- 频道表用 m3u 播放列表，内置 iptv-org 的国内与全球两套源，可在设置里替换，也能自行添加多条自定义源，刷新时与内置源合并去重。
- 拉列表走条件请求（ETag / Last-Modified）：源站没变直接 304，不重下；网络失败回落到上次缓存，不至于白屏。
- 载入后后台并发探测各频道是否有信号（独立连接、单条超时 5 秒），探测不到的先不显示，结果按 6 小时缓存。焦点所在的行不会被移除，避免方向键踩空。
- 播放走 HLS，顶栏显示台名并在 4 秒后淡出；返回键直接退出播放。

### 字幕

- 自动挂接同目录下的外部字幕文件（`.srt` / `.ass` 等），支持手动切换字幕轨。
- 字幕字号分六档（小、标准、大、特大、超大、巨大），底衬透明度分四档，设置页里有实时预览，坐下看一眼再定。

### 设置

- 服务器管理（添加、编辑、测试、删除、启用 / 停用）、扫描与刮削开关、字幕样式、播放行为、扫描规则。
- 外观：浅色 / 深色主题手动切换，界面音效（焦点移动与点击的轻提示音）可单独关掉。播放器与详情页始终跟随深色——这两块的内容压在画面上，换浅底会看不清。
- 凭证管理：TMDB API Key、TMDB 读访问令牌、Fanart API Key。凭证行只显示是否已配，不显示明文，截图分享不会泄露。
- 网络诊断：一条命令跑通各数据源连通性，逐项报结果。
- 关于页显示版本号与构建时间戳，报问题时一句话就能定位到具体是哪个产物。

## 技术栈

- Kotlin + Jetpack Compose TV（Material 3，自维护导航栈）
- Media3 / ExoPlayer 1.11.x（AV1 软解走官方 `decoder_av1` 扩展 + dav1d，native 库在 `app/src/main/jniLibs/`）
- Kotlin Coroutines + Flow（StateFlow 驱动 UI）
- Gradle 9.x / Kotlin 2.3.x / Android Gradle Plugin，targetSdk 36 / minSdk 26
- Coil 2.7 加载海报：磁盘缓存固定 256MB、内存 20%（Coil 默认是「可用空间的 2%」，在这台 2GB 电视上约 77MB；海报多的库很快顶到上限，之后每次冷启动都要重下）
- 自绘设计令牌与组件（颜色、间距、字阶、焦点环、动效），2.2 起统一为青绿主色 + 2dp 双段焦点环；主题走 CompositionLocal，深/浅两套色板共用同一批调用点，切主题不用改页面

## 目录结构

```
app/src/main/java/com/eleventv/tv/
├── ImageCache.kt   # Coil 图片缓存配置（磁盘 256MB / 内存 20%）
├── LocaleHelper.kt # 界面语言 locale 覆盖（attachBaseContext 读 uiLanguage，String Resources 方案）
├── data/
│   ├── model/      # 数据模型与设置
│   ├── scan/       # 文件名解析、扫描器
│   ├── scrape/     # TMDB/豆瓣 刮削、网络诊断、HTTP 基建
│   ├── smb/        # SMB 客户端（smbj）
│   ├── webdav/     # WebDAV 存储
│   ├── storage/    # 存储抽象
│   ├── search/     # 搜索匹配、拼音首字母与索引（纯逻辑）
│   ├── iptv/       # 直播源解析（M3U）、信号探测、列表缓存
│   ├── player/     # SMB 数据源与自适应预读策略
│   ├── store/      # JSON 存储、落盘闸门、密钥盒、数据备份/恢复（BackupManager）
│   ├── util/       # 协程取消工具等小件
│   └── repo/       # 仓储实现
├── ui/
│   ├── FocusRules.kt # 导航落点决策纯函数（页面→标签、返回键两级、详情页↓、选集滚动）
│   ├── HomeFocusRules.kt # 首页落点决策纯函数（空态/主视觉/首行、翻页回绕、返回滚顶）
│   ├── HomeFeed.kt   # 首页主视觉与最近添加的推导规则（纯函数，喂真实媒体库，无假数据）
│   ├── ScrollMemory.kt # 各行的横向滚动位置记忆（按行 id）
│   ├── design/     # 设计令牌（C/D/T/G/M）、深浅色板与焦点视觉
│   ├── components/ # 通用 TV 组件（导航、主视觉、卡片、按钮、进度条与角标、对话框、字段）
│   ├── screens/    # 首页、分类、详情、设置、系列、搜索、引导等页面
│   ├── sound/      # 界面音效（SoundPool）
│   └── player/     # 播放器状态机、Activity 与界面、外部字幕加载
app/src/main/java/androidx/media3/decoder/av1/   # Media3 官方 AV1 扩展的 Java 类（原样引入，未改）
app/src/main/jniLibs/armeabi-v7a/                # libdav1dJNI.so（dav1d + 官方 JNI 编出的 native 库）
app/src/main/res/values/strings.xml              # UI 文案（简中默认 + 缺失键回退源）
app/src/main/res/values-zh-rTW/strings.xml       # 繁体中文（uiLanguage = zh-TW）
app/src/main/res/values-en/strings.xml           # 英文（uiLanguage = en）
```

## 构建

```bash
# 需要 Android SDK（compileSdk 36）与 JDK（Gradle 9.x）
./scripts/build_delivery.sh   # 交付出包：强制 clean，见下方说明

# 仅改代码时快速编译验证（不出交付包）
./gradlew :app:compileDebugKotlin
```

安装前把 `local.properties.example` 复制为 `local.properties`，指向本机 Android SDK，并按需填入 TMDB / Fanart 的 key。该文件含机器路径与凭证，不入库。

`app/src/main/jniLibs/armeabi-v7a/libdav1dJNI.so` 是预编译产物，正常构建直接用，不需要 NDK。只有要换 dav1d 版本或加 ABI 时才重编：先用 meson + ninja 按 NDK 的 clang 交叉编译 dav1d 得到 `libdav1d.a`（`-D_GNU_SOURCE` 才能过 `clock_gettime` 检查），再用 CMake 套 `libraries/decoder_av1/src/main/jni/CMakeLists.txt`（需带 `google/cpu_features`）编 `.so`。注意 `~/Library/Android/sdk/ndk/<ver>/` 那份安装可能不完整（sysroot 缺标准头），完整的在 `AndroidNDK<ver>.app/Contents/NDK/`。

## 代码审查

改动提交前先跑自动门禁（编译 + 单测 + 反模式棘轮 + 版本号 + 交付包完整性）：

```bash
./scripts/pre_review.sh          # 全量
./scripts/pre_review.sh --fast   # 改代码途中随手跑（跳过单测）
```

出包走专用脚本，它把 `clean` 固化成第一步，杜绝增量打包的对齐空洞：

```bash
./scripts/build_delivery.sh      # clean → 编译 → 单测 → assemble → 交付 → 校验 + SHA-256
```

**为什么出包必须 clean**：AGP 增量打包在 dex 重新切片后不重算 ZIP 条目布局，被挪动的 dex 原位留成 150~300KB 空洞。空洞是合法填充，签名、安装、`unzip -tq` 全通过，唯一症状是包体积虚胖——所以门禁里用 `scripts/apk_integrity.py` 单独查条目间空隙与 dex 顺序，超过 100KB 或顺序乱了就拦下，脏包进不了交付。

标准和流程见《代码审查标准与流程.md》（四道门禁 G0–G3、P0/P1/P2 分级、六域清单）；
每版审查记录归档在 `code-review/v<版本>-review.md`，模板见 `scripts/review_record_template.md`。

## 版本管理（git）

源码用 git 管理，`main` 分支线性提交，一版一个提交（提交信息带版本号与 versionCode）。
构建产物、IDE 工作区、`local.properties`、签名私钥均在 `.gitignore` 排除。

**每升一版必须同时更新本文件**：版本号、交付文件名、新增或改变的行为。文档跟着版本走的成本最低，攒几版再补就会出现「README 写的功能在包里找不到」。

**每版交付后同步到 GitHub**（`elevenstone-ui/ElevenTV`，`main` 分支）：只推源码。APK 与源码 zip 是二进制产物，留在本地、不进仓库——历史上塞过的 20MB 包要靠重写整段历史才能清掉，代价远大于便利。

仓库只保留当前版本：历史已压缩为单提交，旧版本产物与旧 tag 不再保留。

新克隆的仓库要先启用版本化的 pre-commit 钩子（提交前自动跑 `pre_review.sh --fast`）：

```bash
git config core.hooksPath scripts/git-hooks
```

常用操作：

```bash
git log --oneline                 # 一版一行，便于对照历史包
git show v2.2.8                  # 某一版改了哪些文件（tag 与提交信息同名）
git diff eb63a75..HEAD            # 与旧基线比差异
git revert <commit>               # 整版回退（比手工还原更安全）
```

历史交付包（`ElevenTV-*.apk`）与源码包仍在仓库外单独留档，不纳入 git——体积大、
且需要保留二进制原件用于回滚对比。

## 说明

- 数据全部保存在本机与用户自己的 NAS；刮削时只把片名等文本发送给数据源，不上传视频文件。
- 本项目使用 TMDB API，但未获得 TMDB 认可或认证；部分剧照来自 Fanart.tv，版权归原作者所有。关于页保留了这两条必需的署名声明，删掉等于违反使用条款，会导致 key 被封、刮削失效。
