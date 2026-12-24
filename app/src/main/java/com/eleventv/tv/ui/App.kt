package com.eleventv.tv.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.rememberLazyListState
import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import com.eleventv.tv.R
import com.eleventv.tv.data.iptv.LiveChannel
import com.eleventv.tv.data.model.ArtworkCandidates
import com.eleventv.tv.data.model.ArtworkKind
import com.eleventv.tv.data.model.JobStatus
import com.eleventv.tv.data.model.LibraryEntry
import com.eleventv.tv.data.model.MediaFile
import com.eleventv.tv.data.model.MediaKind
import com.eleventv.tv.data.model.PlaybackRecord
import com.eleventv.tv.data.model.StillCandidates
import com.eleventv.tv.data.model.TitleSummary
import com.eleventv.tv.data.repo.ElevenRepository
import com.eleventv.tv.data.repo.continueFileFor
import com.eleventv.tv.data.repo.toSummary
import com.eleventv.tv.data.scrape.ScrapeHit
import com.eleventv.tv.ui.components.ConfirmDialog
import com.eleventv.tv.ui.components.FranchiseArtworkDialog
import com.eleventv.tv.ui.components.KeyHintBar
import com.eleventv.tv.ui.components.NavItem
import com.eleventv.tv.ui.components.ArtworkDialog
import com.eleventv.tv.ui.components.RematchDialog
import com.eleventv.tv.ui.components.TvNavBar
import com.eleventv.tv.ui.design.C
import com.eleventv.tv.ui.design.ElevenTheme
import com.eleventv.tv.ui.player.PlayerActivity
import com.eleventv.tv.ui.screens.BrowseScreen
import com.eleventv.tv.ui.screens.CollectionScreen
import com.eleventv.tv.ui.screens.DetailScreen
import com.eleventv.tv.ui.screens.FranchiseDetailScreen
import com.eleventv.tv.ui.screens.FranchiseScreen
import com.eleventv.tv.ui.screens.HomeScreen
import com.eleventv.tv.ui.screens.LiveScreen
import com.eleventv.tv.ui.screens.landHomeEntry
import com.eleventv.tv.ui.screens.OnboardingScreen
import com.eleventv.tv.ui.screens.SearchScreen
import com.eleventv.tv.ui.screens.SettingsScreen
import com.eleventv.tv.ui.screens.UnmatchedScreen
import com.eleventv.tv.ui.screens.settings.SettingsSectionScreen
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** 目的地。TV 应用只有这么几个，不需要引 Navigation-Compose。 */
sealed interface Screen {
    data object Onboarding : Screen
    data object Home : Screen
    data class Browse(val kind: MediaKind) : Screen
    data class Detail(val entryId: String) : Screen

    /**
     * 同标签海报墙。
     *
     * [genre] 与 [person] 二选一（都为空时页面就是空的）：
     * 前者来自详情页的类型标签，后者来自演员卡。
     *
     * 当前停在「电影」还是「剧集」不放在这里：那是用户在这一屏里的操作状态，
     * 由路由层的 `collectionGroupMovies` 保管，进出详情页不会丢。
     */
    data class Collection(
        val label: String,
        val genre: String? = null,
        val person: String? = null,
    ) : Screen

    /** 系列分类列表页：按系列名展示入口（哈利波特 / 复仇者联盟…） */
    data object Franchises : Screen

    /** 某系列下的全部电影 */
    data class FranchiseDetail(val name: String) : Screen

    /** 搜索页：分类/排序/类型/年份筛选 + 首字母搜索 */
    data object Search : Screen

    /** 直播页：国内/全球两栏目，M3U 源自动刷新 */
    data object Live : Screen

    /** 未命中清单页（2.4.17）：未刮削条目 + 失败原因 + 重新匹配 / 重新刮削入口 */
    data object Unmatched : Screen

    data object Settings : Screen

    /**
     * 设置二级页（规范 3.6 的七个分类）。
     *
     * [id] 用 [com.eleventv.tv.ui.screens.SettingsSectionId] 里的常量。
     * 单独成一个 Screen 而不是在设置页里翻页：入栈后返回键走 `PopStack`，
     * 正好回到设置首页，并且能复用路由层已有的「焦点还给来源」机制。
     */
    data class SettingsSection(val id: String) : Screen
}

/**
 * 应用外壳与路由。
 *
 * ## 启动流程
 *
 * 没有服务器 → 添加 NAS（SMB / WebDAV / NFS）引导；有服务器 → 直接进首页。
 * 进首页后若开了「启动时自动扫描」，后台自动扫一遍并接着刮削；
 * 手动触发入口保留在设置页。
 */
@Composable
fun AppRoot(
    repo: ElevenRepository,
    onPlayFile: (LibraryEntry, MediaFile) -> Unit,
    /** 根页面确认退出后真正结束 Activity */
    onExitApp: () -> Unit = {},
    /**
     * 是否接管返回键。
     *
     * 启动页显示期间传 false，由外层把返回吃掉。
     * 之前靠"后注册的 BackHandler 优先"来做这件事，但这里面的返回处理器
     * 要等首页挂载（第二帧）才注册，注册顺序和书写顺序相反，时不时就抢错。
     * 现在两边用**互斥的 enabled**，谁生效只取决于状态，不取决于顺序。
     */
    backEnabled: Boolean = true,
) {
    val ready by repo.ready.collectAsState()
    val servers by repo.servers.collectAsState()
    val settings by repo.settings.collectAsState()
    val library by repo.library.collectAsState()
    val playback by repo.playback.collectAsState()
    val scanJob by repo.scanJob.collectAsState()
    val scrapeJob by repo.scrapeJob.collectAsState()
    val scrapeFailures by repo.scrapeFailures.collectAsState()
    val libraryStorageFault by repo.libraryStorageFault.collectAsState()
    val libraryHealth by repo.libraryHealth.collectAsState()
    val storageHealth by repo.storageHealth.collectAsState()
    val playerFailure by repo.playerFailure.collectAsState()

    // 未命中清单（2.4.17）：未刮削条目按失败类别排序（同类原因连成一片，一眼看出这轮是
    // 429、详情失败还是真搜不到），供「未命中清单」页与媒体库设置按钮计数共用
    val unmatchedEntries = remember(library, scrapeFailures) {
        library.entries.filterNot { it.scraped }
            .sortedBy { e -> scrapeFailures[e.id]?.category?.ordinal ?: Int.MAX_VALUE }
    }

    val scope = rememberCoroutineScope()
    var stack by remember { mutableStateOf<List<Screen>>(emptyList()) }

    /**
     * 当前扫描协程。所有扫描入口（自动 / 首页 / 设置页）都必须走 [startScan]，
     * 「停止扫描」才能取消到真正干活的那条协程。
     *
     * 以前各处直接 `scope.launch { repo.scan() }`，Job 用完就丢，界面上没有任何
     * 办法让一次长时间扫描停下来。repo.scan() 内部靠 ensureActive() 响应取消，
     * 且取消发生在写盘之前（CancellationException 在 backup/saveLibrary 之前抛出），
     * 所以取消不会写出半个媒体库；finally 里也会解锁 scanMutex，下次能正常再扫。
     */
    var scanTask by remember { mutableStateOf<Job?>(null) }
    fun startScan(forceFull: Boolean = false) {
        // 用 isCompleted 而不是 isActive：取消后到 catch/finally 解锁 scanMutex 之间
        // 还有一小段窗口，此时 isActive 已是 false 但协程尚未真正结束。若这时放行，
        // 新的 repo.scan() 会撞上还没解开的锁、tryLock 直接 return，用户点了没反应。
        // 保留 Job 引用、等它彻底完成再允许重扫，就没有这个假死窗口。
        val task = scanTask
        if (task != null && !task.isCompleted) return
        scanTask = scope.launch { repo.scan(forceFull) }
    }
    fun stopScan() {
        scanTask?.cancel()
    }

    /**
     * 从详情页返回时要把焦点还给哪个条目。
     *
     * 导航是自己维护的栈，切换页面时内容树整体重建、页面内部状态（滚动位置、焦点）
     * 不保留，焦点会落到组合里最靠前的可聚焦元素——顶部菜单。用户点开一张海报、
     * 看一眼详情再退回来，遥控器就跑到菜单上了，得重新往下找。
     * 所以在这里记下「用户点开的是哪一张」，返回首页/分类页时由列表把它滚进视野并聚焦。
     */
    var returnFocusId by remember { mutableStateOf<String?>(null) }

    /**
     * 首页返回时焦点该落在哪一行（行 id，如 "continue" / "recent" / "movie"）。
     *
     * 光有 [returnFocusId] 不够：2.2 起首页多了「最近添加」行，同一部片经常同时出现在
     * 最近添加和它的类型行里。只按条目 id 找，会命中**列表里第一个**含它的行——
     * 用户在「动漫」行点开、退回来却落在「最近添加」，等于把翻找的力气白费。
     * 所以点开时把行 id 一并记下，首页优先用这一行。
     */
    var homeReturnRowId by remember { mutableStateOf<String?>(null) }

    /**
     * 「系列」页要还焦点给哪一张系列卡（形如 "franchise::异形"）。
     *
     * 独立于 [returnFocusId]：后者在 FranchiseDetail 页内任一电影海报聚焦时会被清空
     * （`onFocusHandled`），若系列卡焦点也塞在同一槽位，退到系列列表时已被清掉，
     * 焦点就落到顶部菜单。分离后电影详情页的聚焦不影响系列卡焦点意图。
     */
    var franchiseReturnFocusId by remember { mutableStateOf<String?>(null) }

    /**
     * 同标签海报墙当前停在哪个分组（true = 电影）。
     *
     * 放在路由层而不是海报墙内部：从墙里点进详情再退回来时，页面整体重建，
     * 局部状态会丢，用户刚切到的「剧集」会跳回「电影」。
     */
    var collectionGroupMovies by remember { mutableStateOf(false) }

    /**
     * 一次性意图：把顶部菜单的焦点落到指定菜单项（如 "series" / "settings"）。
     *
     * 问题1：从海报墙（电影/剧集/动漫/综艺/系列）按返回退回该页时，焦点应回到
     * 对应的顶部菜单项，而不是默认的「首页」。进入该顶层页时记下意图，交给
     * [TvNavBar] 消费（requestFocus 后经 onFocusHandled 清掉）。
     * 问题2：设置页点击某按钮后焦点被带离，回到设置页时把意图设成 "settings"，
     * 让焦点保留在设置菜单项上。
     */
    var navFocusIntent by remember { mutableStateOf<String?>(null) }

    /**
     * 从设置二级页返回设置首页时，焦点该落在哪张分类卡（分类 id）。
     *
     * 与 [returnFocusId] 分开：那个槽位是海报网格的（条目 id），设置卡不是条目，
     * 混用会让海报网格拿到一个找不到的分类 id。
     */
    var settingsReturnFocusId by remember { mutableStateOf<String?>(null) }

    /**
     * 一次性意图：进入分类页时是否主动把焦点交给第一张海报。
     *
     * 首页的「查看全部」点下去时焦点在内容区，页面一换原节点消失，焦点会落回顶部菜单的
     * 「首页」标签上。从顶部菜单切过去则相反——焦点本来就该留在标签上（按↓才进海报墙）。
     * 两种来路在这里分开记，进入后由 [BrowseScreen] 消费并清掉。
     */
    var contentFocusIntent by remember { mutableStateOf(false) }

    /**
     * 重新匹配（错配纠正）弹窗。
     *
     * 详情页「重新匹配」打开它：拉当前条目的候选让用户挑正确那条，选完走
     * `lockMatch` 写回并锁定。已锁定的条目点进来是「解除锁定」，直接 `unlockMatch`。
     * 候选拉取是 suspend + 网络请求，弹窗打开先显示 loading，候选回来再渲染列表。
     */
    var rematchFor by remember { mutableStateOf<Screen.Detail?>(null) }
    var rematchCandidates by remember { mutableStateOf<List<ScrapeHit>>(emptyList()) }
    var rematchLoading by remember { mutableStateOf(false) }

    /**
     * 候选请求 Job 与代际号（P1-2）。
     *
     * 关闭弹窗 / 改选条目 / 连续输入关键词时旧请求必须取消，且晚到的响应按代际丢弃：
     * 旧实现每次请求都直接 `scope.launch`，A 的响应晚于 B 返回时会把 A 的候选写进
     * B 的弹窗，用户点选后 `lockMatch(B, A的hit)` 把 B 锁定到错误作品上（且 matchLocked
     * 之后自动刮削不再纠正）。关键词搜索同理，旧词的响应会覆盖新词的结果。
     */
    var rematchJob by remember { mutableStateOf<Job?>(null) }
    var rematchSeq by remember { mutableStateOf(0) }

    /**
     * 更换图片（2.4.1）弹窗状态。
     *
     * 与重新匹配同款代际号 + 可取消 Job：关闭/重试时旧候选响应晚到必须丢弃，
     * 否则会把上一份列表写进当前条目的弹窗（用户点选后锁错图片）。
     */
    var artworkFor by remember { mutableStateOf<String?>(null) }
    var artworkCandidates by remember { mutableStateOf<ArtworkCandidates?>(null) }
    var artworkLoading by remember { mutableStateOf(false) }
    var artworkJob by remember { mutableStateOf<Job?>(null) }
    var artworkSeq by remember { mutableStateOf(0) }

    /** 单集剧照候选（2.4.2）：当前正在编辑的集 + 该集候选；与标题图片各自独立代际号/Job。 */
    var artworkStillFileId by remember { mutableStateOf<String?>(null) }
    var artworkStillCandidates by remember { mutableStateOf<StillCandidates?>(null) }
    var artworkStillLoading by remember { mutableStateOf(false) }
    var artworkStillJob by remember { mutableStateOf<Job?>(null) }
    var artworkStillSeq by remember { mutableStateOf(0) }

    /** 「系列」封面弹窗（2.4.2）状态，与详情页图片弹窗同款代际号 + 可取消 Job。 */
    var franchiseArtworkFor by remember { mutableStateOf<String?>(null) }
    var franchiseArtworkCandidates by remember { mutableStateOf<ArtworkCandidates?>(null) }
    var franchiseArtworkLoading by remember { mutableStateOf(false) }
    var franchiseArtworkJob by remember { mutableStateOf<Job?>(null) }
    var franchiseArtworkSeq by remember { mutableStateOf(0) }

    // 直播页起播频道要 startActivity 跳到 PlayerActivity，图片选择失败要弹 Toast，
    // 这里在组合层拿到 context 供回调使用（声明提前到本地函数之前）
    val context = LocalContext.current

    fun startArtworkFetch(entryId: String) {
        artworkJob?.cancel()
        val seq = ++artworkSeq
        artworkLoading = true
        artworkJob = scope.launch {
            val loaded = try {
                repo.artworkCandidates(entryId)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                // 网络/解析异常按拉取失败处理，由弹窗给出重试入口
                ArtworkCandidates(fetchFailed = true)
            }
            if (seq != artworkSeq || artworkFor != entryId) return@launch
            artworkCandidates = loaded
            artworkLoading = false
            if (repo.entry(entryId) == null) artworkFor = null
        }
    }

    fun startStillFetch(entryId: String, fileId: String) {
        artworkStillJob?.cancel()
        val seq = ++artworkStillSeq
        artworkStillLoading = true
        artworkStillCandidates = null
        artworkStillJob = scope.launch {
            val loaded = try {
                repo.episodeStillCandidates(entryId, fileId)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                StillCandidates(fetchFailed = true)
            }
            if (seq != artworkStillSeq || artworkFor != entryId || artworkStillFileId != fileId) {
                return@launch
            }
            artworkStillCandidates = loaded
            artworkStillLoading = false
        }
    }

    fun openArtwork(entryId: String) {
        artworkFor = entryId
        artworkCandidates = null
        startArtworkFetch(entryId)
        // 剧集条目预载一集（当前正在看的那集；没看过取第一集）的单集剧照候选，
        // 用户切到「单集剧照」页即可直接挑；电影不预载。
        val entry = repo.entry(entryId)
        val currentFileId = playback.firstOrNull { it.entryId == entryId }?.fileId
        val defaultFile = if (entry != null && entry.kind != MediaKind.MOVIE) {
            entry.files.firstOrNull { it.id == currentFileId }
                ?: entry.files.minWithOrNull(
                    compareBy({ it.seasonNumber }, { it.episodeNumber }, { it.fileName }),
                )
        } else {
            null
        }
        artworkStillJob?.cancel()
        artworkStillSeq++
        artworkStillFileId = defaultFile?.id
        artworkStillCandidates = null
        artworkStillLoading = false
        if (defaultFile != null) startStillFetch(entryId, defaultFile.id)
    }

    fun closeArtwork() {
        artworkSeq++
        artworkJob?.cancel()
        artworkJob = null
        artworkFor = null
        artworkCandidates = null
        artworkLoading = false
        artworkStillSeq++
        artworkStillJob?.cancel()
        artworkStillJob = null
        artworkStillFileId = null
        artworkStillCandidates = null
        artworkStillLoading = false
    }

    fun selectArtworkStill(entryId: String, fileId: String) {
        if (artworkFor != entryId || artworkStillFileId == fileId) return
        artworkStillFileId = fileId
        startStillFetch(entryId, fileId)
    }

    fun showArtworkChooseFailed() {
        runCatching {
            android.widget.Toast.makeText(
                context,
                context.getString(R.string.artwork_choose_failed),
                android.widget.Toast.LENGTH_SHORT,
            ).show()
        }
    }

    fun chooseArtwork(entryId: String, kind: ArtworkKind, url: String?) {
        scope.launch {
            // 2.4.10 审查 P3-12：异常捕获 + 仅当弹窗仍属于该条目时才关闭，
            // 避免异步落盘期间用户打开别的条目弹窗被旧协程误关
            val done = runCatching { repo.chooseArtwork(entryId, kind, url) }.getOrNull() != null
            if (done) {
                if (artworkFor == entryId) closeArtwork()
            } else {
                showArtworkChooseFailed()
            }
        }
    }

    fun chooseArtworkStill(entryId: String, fileId: String, url: String?) {
        scope.launch {
            val done = runCatching { repo.chooseEpisodeStill(entryId, fileId, url) }.getOrNull() != null
            if (done) {
                if (artworkFor == entryId) closeArtwork()
            } else {
                showArtworkChooseFailed()
            }
        }
    }

    fun startFranchiseArtworkFetch(name: String) {
        franchiseArtworkJob?.cancel()
        val seq = ++franchiseArtworkSeq
        franchiseArtworkLoading = true
        franchiseArtworkJob = scope.launch {
            val loaded = try {
                repo.franchiseCandidates(name)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                ArtworkCandidates(fetchFailed = true)
            }
            if (seq != franchiseArtworkSeq || franchiseArtworkFor != name) return@launch
            franchiseArtworkCandidates = loaded
            franchiseArtworkLoading = false
        }
    }

    fun openFranchiseArtwork(name: String) {
        franchiseArtworkFor = name
        franchiseArtworkCandidates = null
        startFranchiseArtworkFetch(name)
    }

    fun closeFranchiseArtwork() {
        franchiseArtworkSeq++
        franchiseArtworkJob?.cancel()
        franchiseArtworkJob = null
        franchiseArtworkFor = null
        franchiseArtworkCandidates = null
        franchiseArtworkLoading = false
    }

    fun chooseFranchisePoster(name: String, url: String?) {
        scope.launch {
            val ok = runCatching { repo.chooseFranchisePoster(name, url) }.getOrDefault(false)
            if (ok) {
                if (franchiseArtworkFor == name) closeFranchiseArtwork()
            } else {
                showArtworkChooseFailed()
            }
        }
    }

    fun startRematchFetch(entryId: String, fetch: suspend () -> List<ScrapeHit>) {
        rematchJob?.cancel()
        val seq = ++rematchSeq
        rematchLoading = true
        rematchJob = scope.launch {
            val hits = try {
                fetch()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                // 网络/解析异常一律按「没有候选」处理，别让 loading 永久卡住或把页面带崩
                emptyList()
            }
            // 已被关闭 / 被更新的请求顶替 / 弹窗已切到别的条目：本次结果作废
            if (seq != rematchSeq || rematchFor?.entryId != entryId) return@launch
            rematchCandidates = hits
            rematchLoading = false
            // 拉候选时用户可能已经离开详情页；条目没了就关掉弹窗，避免悬空
            if (repo.entry(entryId) == null) rematchFor = null
        }
    }

    fun openRematch(entryId: String) {
        rematchFor = Screen.Detail(entryId)
        rematchCandidates = emptyList()
        startRematchFetch(entryId) { repo.matchCandidates(entryId) }
    }

    /** 重新匹配弹窗里的关键词搜索：阶梯词覆盖不了中英跨语言（三体 → Three-Body） */
    fun searchRematch(entryId: String, keyword: String) {
        rematchCandidates = emptyList()
        startRematchFetch(entryId) { repo.searchHits(entryId, keyword) }
    }

    fun closeRematch() {
        rematchSeq++
        rematchJob?.cancel()
        rematchJob = null
        rematchFor = null
        rematchCandidates = emptyList()
        rematchLoading = false
    }

    fun pickRematch(entryId: String, hit: ScrapeHit) {
        scope.launch {
            repo.lockMatch(entryId, hit)
            closeRematch()
        }
    }

    fun unlockRematch(entryId: String) {
        scope.launch {
            repo.unlockMatch(entryId)
            closeRematch()
        }
    }

    // 首次载入完成后决定入口；添加完服务器后自动从引导页进首页
    LaunchedEffect(ready, servers.size) {
        if (!ready) return@LaunchedEffect
        val entry = if (servers.isEmpty()) Screen.Onboarding else Screen.Home
        when {
            stack.isEmpty() -> stack = listOf(entry)
            stack.last() == Screen.Onboarding && servers.isNotEmpty() -> stack = listOf(Screen.Home)
        }
    }

    // 启动时自动扫描：**每次启动只触发一次**。
    // 以前 key 里带 servers.size，于是新增/删除一台服务器就会立刻整库重扫（扫描完还会
    // 接着自动刮削），和设置页那句「启动时自动扫描」的说明对不上，也白烧网络。
    var autoScanStarted by remember { mutableStateOf(false) }
    LaunchedEffect(ready, servers.isNotEmpty()) {
        if (!ready || servers.isEmpty() || autoScanStarted) return@LaunchedEffect
        autoScanStarted = true
        if (settings.autoScanOnStart) startScan()
    }

    val current = stack.lastOrNull() ?: return

    fun go(target: Screen) {
        when (target) {
            // 主动切到顶层页面时清掉恢复意图：否则焦点会莫名跳到某张旧卡上
            Screen.Home, Screen.Settings, Screen.Onboarding, Screen.Franchises, Screen.Search, Screen.Live -> {
                returnFocusId = null
                homeReturnRowId = null
                franchiseReturnFocusId = null
                settingsReturnFocusId = null
                stack = listOf(target)
            }

            else -> {
                // 入栈详情页才记录「退出后焦点该回到哪」
                if (target is Screen.Detail) returnFocusId = target.entryId
                // 系列卡焦点独立存放：从系列详情退回系列列表时用它，不被电影详情聚焦清掉
                if (target is Screen.FranchiseDetail) franchiseReturnFocusId = "franchise::" + target.name
                stack = stack + target
            }
        }
    }

    /**
     * 根页面按返回时的退出确认。
     *
     * 遥控器的返回键和方向键挨得近，以前在首页误触一下就退回电视桌面，还得重新启动、
     * 等启动页、等扫描。改成二次确认，且**默认焦点落在「取消」**上：误触再误按一次 OK
     * 也只是回到界面，不会直接退出。
     */
    var confirmExit by remember { mutableStateOf(false) }

    // 一个返回处理器覆盖全部层级，别拆成多个：Compose 的 BackHandler 是"后注册者优先"，
    // 两个都处于 enabled 时会互相盖掉，行为取决于书写顺序，很容易改出 regress。
    //
    // 判定顺序：先问"是不是在首页"（唯一谈退出的地方），再逐层回退。
    // 三个踩过的坑，改动时别再踩回去：
    // 1. 别拿栈深度判断"是否在根部"——顶层页面入栈时 `go()` 会把栈重置成
    //    `listOf(设置页)`，size 就是 1，`size > 1` 不成立；
    // 2. 别把 enabled 绑到 `!confirmExit` 上——弹窗开着时这个 handler 整个失效，
    //    TV 上 Compose Dialog 没拿到焦点时收不到返回键，按键会穿透到 Activity，
    //    dispatcher 里一个 enabled 的都没有，系统就按默认行为把应用关了；
    // 3. 引导页必须显式吞掉返回，否则同样会穿透。
    val showNav = FocusRules.hasNavBar(current)
    // 「页面 → 顶部菜单标签」是纯决策，抽到 FocusRules 由单测守住
    // （尤其纪录片 DOCUMENTARY 归到 series 那条，漏过一次导致返回焦点掉落）
    val navSelected = FocusRules.navTabFor(current)

    // 顶部菜单当前是否持有焦点。由 TvNavBar 上报，用来实现两级返回：
    // 焦点在内容区（海报/设置项）时先把它拉回顶部菜单对应项，焦点已在菜单上才真正退页。
    var navHasFocus by remember { mutableStateOf(false) }

    // 菜单 ↔ 内容 的焦点桥：下键固定落到第一张卡，上键固定回到当前页的标签。
    // 换页时 AppRoot 必然重组，所以在组合期直接同步：子组件本次组合就能读到新值。
    // 原来放在 SideEffect 里要等组合提交后才写回，换页首帧的子组件会读到上一页的
    // 入口类型/菜单可见性，焦点桥多重组一次甚至落错位置（B-13-4）。
    val navFocus = remember { NavFocusState() }
    navFocus.focusNavTab = { navFocusIntent = navSelected }
    // 换页时更新内容入口类型：海报网格据此挂/摘 contentEntry，
    // 搜索页挂输入框、设置页挂首按钮，避免菜单↓被海报网格抢走或无人接。
    navFocus.contentEntryTarget = FocusRules.contentEntryTarget(current)
    // 合集/系列详情页没有顶部菜单，首行按↑不能被 focusNavTab 吞掉（B-07）
    navFocus.hasNavBar = showNav

    // 进入带顶部菜单的页面时清掉上一页残留的菜单焦点态，避免刚进页面就被当成“已在菜单”
    LaunchedEffect(current) { navHasFocus = false }

    // 首页竖向滚动位置。放在这里（BackHandler 之前）是因为：从内容区按返回键把焦点还给
    // 顶部菜单时，得顺手把首页滚回顶部——否则主视觉还在视口外，再按↓找不到内容入口。
    val homeScroll = rememberLazyListState()

    BackHandler(enabled = backEnabled) {
        // 决策交给纯函数 FocusRules（单测覆盖全部分支），这里只执行副作用
        when (
            FocusRules.backAction(
                confirmExit = confirmExit,
                onboarding = current == Screen.Onboarding,
                showNav = showNav,
                navHasFocus = navHasFocus,
                home = current == Screen.Home,
                stackSize = stack.size,
            )
        ) {
            BackAction.CancelExit -> confirmExit = false
            BackAction.Swallow -> Unit
            // 焦点在内容区：先还给顶部菜单当前项，不切页（剧集墙按返回落「剧集」）
            BackAction.FocusNavTab -> {
                navFocusIntent = navSelected
            }
            // 焦点已在菜单且非首页：回首页，焦点落「首页」标签。
            // 比直接退应用安全：返回键与方向键挨着，误触不该退到桌面。
            BackAction.GoHome -> {
                go(Screen.Home)
                navFocusIntent = "home"
            }
            BackAction.ConfirmExit -> confirmExit = true
            BackAction.PopStack -> stack = stack.dropLast(1)
            BackAction.HomeStack -> stack = listOf(Screen.Home)
        }
    }

    // 焦点回到顶部菜单、且当前在首页时，把竖向滚动滚回顶部。
    //
    // **必须等焦点真的离开内容卡再滚**：曾经在返回键处理里直接 scrollToItem(0)，
    // 那时焦点还压在卡片上，卡片的 bringIntoView 会把列表又拽回去，两边打架——
    // 模拟器时序侥幸能过，电视上（API 28）就表现为「按返回什么都不动、还下不去」。
    // 改成观察 navHasFocus：菜单拿到焦点之后再滚，卡片已经失焦，不会抢。
    //
    // 不滚的后果：焦点落到「首页」标签后主视觉还在视口外、没参与组合，
    // 再按↓请求 contentEntry 会失败，焦点卡在菜单上。
    LaunchedEffect(navHasFocus, current) {
        // 规则在 HomeFocusRules.returnScrollsToTop（首页 + 菜单已拿到焦点）
        if (HomeFocusRules.returnScrollsToTop(current, navHasFocus)) {
            homeScroll.scrollToItem(0)
        }
    }

    // 首页行由「媒体库 + 播放记录」计算。key 只保留属于媒体库的播放记录：
    // 播放器写进度时，已删除条目或外部来源的记录变动不会让首页整表重算。
    val homePlayback = remember(library, playback) {
        playback.filter { repo.entry(it.entryId) != null }
    }
    // 2.4.18：首页类型栏目按设置隐藏 / 重排（主视觉与「最近添加」不受影响）
    val homeRows = remember(library, homePlayback, settings.homeKindOrder, settings.homeHiddenKinds) {
        HomeLayout.apply(
            repo.homeRows(),
            order = settings.homeKindOrder,
            hidden = settings.homeHiddenKinds,
        )
    }

    /**
     * 首页的主视觉与「最近添加」。
     *
     * 两者都由真实媒体库推导（[HomeFeed]），不放在仓储里：它们只在首页出现，
     * 且不涉及扫描、播放或落盘。播放记录先建索引，避免每条目录都线性查找一遍。
     *
     * 2.2.9：下面 browseItems / collectionMovies / collectionSeries / franchiseDetailItems
     * 四处也改用这张表（原来是 `playback.firstOrNull { it.entryId == entry.id }`）。
     * 500 条目 × 300 条记录 = 每次切页 15 万次比较，而且这段跑在**主线程的组合阶段**；
     * SearchScreen 早就用索引查了，这里显然是漏改。
     */
    val playbackByEntry = remember(playback) { playback.associateBy { it.entryId } }
    val homeHeroes = remember(library, playbackByEntry) {
        HomeFeed.continueHeroes(library.entries, playbackByEntry)
    }
    // 2.3.9（审查 P2-6）：最近添加的整库排序在仓储后台预计算好（recentEntries），
    // 这里只截取前 12 条并映射摘要，主线程不再 O(N log N) 排序。
    val homeRecent = remember(library, playbackByEntry) {
        HomeFeed.recentlyAdded(repo.recentEntries(), playbackByEntry, presorted = true)
    }

    /**
     * 首页的竖向滚动位置与各行横向位置。
     *
     * 必须放在路由层：页面切换时内容树整体重建，页面内部的 `remember` 全部丢弃；
     * 状态留在这里，用户从设置页或详情页回来时能落回原处（规范 7.3）。
     */
    val homeRowScroll = remember { RowScrollMemory() }
    val browseEntries = remember(library, current) {
        (current as? Screen.Browse)?.let { screen -> repo.titlesOf(screen.kind) }.orEmpty()
    }
    val browseItems = rememberSummaries(browseEntries, playbackByEntry)

    // 同标签海报墙：电影与剧集分开算，页面里再用标签切换
    val collection = current as? Screen.Collection
    val collectionMovieEntries = remember(library, collection) {
        collection?.let { filter -> repo.titlesOfCollection(filter, moviesOnly = true) }.orEmpty()
    }
    val collectionMovies = rememberSummaries(collectionMovieEntries, playbackByEntry)
    val collectionSeriesEntries = remember(library, collection) {
        collection?.let { filter -> repo.titlesOfCollection(filter, moviesOnly = false) }.orEmpty()
    }
    val collectionSeries = rememberSummaries(collectionSeriesEntries, playbackByEntry)

    // 系列分类页：系列入口列表 + 当前打开的某系列下的全部电影
    val franchiseList = remember(library) { repo.franchises() }
    val franchiseDetail = current as? Screen.FranchiseDetail
    val franchiseEntries = remember(library, franchiseDetail) {
        franchiseDetail?.let { screen -> repo.titlesOfFranchise(screen.name) }.orEmpty()
    }
    val franchiseDetailItems = rememberSummaries(franchiseEntries, playbackByEntry)

    // 界面语言：把当前语言对应的 Resources 挂在树根。
    //
    // `stringResource` 内部读的就是 `LocalResources`，所以语言一变、settings 一更新，
    // 这里换成新资源、整棵树重组就能拿到新文案——不需要 Activity.recreate()。
    // 以前走 recreate 的代价很大：Compose 状态全丢（下面 stack 是 remember 不是
    // rememberSaveable，于是直接弹回首页）、首页预览的 ExoPlayer 释放再重建、
    // 画面黑一下。日志里能直接看到这串：ExoPlayerImpl Release → BufferQueue disconnect
    // → ExoPlayerImpl Init。
    //
    // 只换 Resources 不换 LocalContext：LocalContext 仍是 Activity，Toast、Coil、
    // 以及任何要拿 Activity 的地方都照旧；Resources 是独立的，不污染进程里别的 context。
    val stringsResources = remember(context, settings.uiLanguage) {
        com.eleventv.tv.LocaleHelper.localizedResources(context, settings.uiLanguage)
    }
    val stringsConfiguration = remember(stringsResources) { stringsResources.configuration }

    CompositionLocalProvider(
        LocalNavFocus provides navFocus,
        LocalRowScrollMemory provides homeRowScroll,
        LocalResources provides stringsResources,
        LocalConfiguration provides stringsConfiguration,
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(C.Ink0),
        ) {
            Column(Modifier.fillMaxSize()) {
                if (showNav) {
                    TvNavBar(
                        selectedId = navSelected,
                        onSelect = { item: NavItem ->
                            navHasFocus = true
                            navFocusIntent = null
                            // 从菜单切过去：焦点留在标签上，别把内容区抢走
                            contentFocusIntent = false
                            when (item.id) {
                                "home" -> go(Screen.Home)
                                "settings" -> go(Screen.Settings)
                                "franchise" -> go(Screen.Franchises)
                                "search" -> go(Screen.Search)
                                "live" -> go(Screen.Live)
                                else -> MediaKind.entries
                                    .firstOrNull { it.name.lowercase() == item.id }
                                    ?.let { go(Screen.Browse(it)) }
                            }
                        },
                        initialFocusId = navFocusIntent,
                        onFocusHandled = { navFocusIntent = null },
                        onNavFocusChanged = { navHasFocus = it },
                        // 下键固定落到内容区入口；没有内容页（如设置页还没挂入口）时
                        // requestFocus 会失败，返回 false 让按键退回空间导航，不至于卡住
                        onDownFromNav = {
                            if (current == Screen.Home) {
                                // 首页的落点由 HomeFocusRules 决策（空态按钮 / 主视觉主按钮 / 首行首卡），
                                // 执行交给 landHomeEntry：逐帧重试，落主视觉后把滚动拉回顶部。
                                // 以前这里手写了一份同样的重试+滚顶，和 HomeScreen 里那两份重复。
                                scope.launch {
                                    landHomeEntry(
                                        target = HomeFocusRules.entry(
                                            emptyActionAvailable = library.entries.isEmpty(),
                                            heroCount = homeHeroes.size,
                                        ),
                                        entryRequester = navFocus.contentEntry,
                                        pageScroll = homeScroll,
                                        navFocus = navFocus,
                                    )
                                }
                                true
                            } else {
                                runCatching { navFocus.contentEntry.requestFocus() }.isSuccess
                            }
                        },
                    )
                }

            Box(Modifier.weight(1f)) {
                when (current) {
                    Screen.Onboarding -> OnboardingScreen(
                        onTest = { server -> repo.testServer(server) },
                        onSave = { server -> scope.launch { repo.saveServer(server) } },
                        onBrowse = { server, path -> repo.browse(server, path) },
                    )

                    Screen.Home -> HomeScreen(
                        rows = homeRows,
                        heroes = homeHeroes,
                        recent = homeRecent,
                        libraryEmpty = library.entries.isEmpty(),
                        scanning = scanJob,
                        scraping = scrapeJob,
                        hasServers = servers.isNotEmpty(),
                        onOpenTitle = { rowId, summary ->
                            homeReturnRowId = rowId
                            go(Screen.Detail(summary.id))
                        },
                        // 「继续播放」行不进详情页，按续播口径（上次那集）直接起播
                        onPlayContinue = { summary ->
                            val entry = repo.entry(summary.id) ?: return@HomeScreen
                            val file = entry.continueFileFor(playbackByEntry[entry.id])
                                ?: return@HomeScreen
                            onPlayFile(entry, file)
                        },
                        // 主视觉播放沿用同一条续播口径，避免「主视觉从头播、继续观看行接着播」
                        onPlayHero = { id ->
                            val entry = repo.entry(id)
                            val file = entry?.continueFileFor(playbackByEntry[id])
                            if (entry != null && file != null) onPlayFile(entry, file)
                        },
                        onViewAll = { kind ->
                            // 从内容区进分类页：进来直接把焦点交给第一张海报
                            contentFocusIntent = true
                            go(Screen.Browse(kind))
                        },
                        onScan = { startScan() },
                        onStopScan = { stopScan() },
                        onScrape = { scope.launch { repo.scrapeAll() } },
                        onAddServer = { go(Screen.Settings) },
                        pageScroll = homeScroll,
                        focusId = returnFocusId,
                        focusRowId = homeReturnRowId,
                        onFocusHandled = {
                            returnFocusId = null
                            homeReturnRowId = null
                        },
                    )

                    is Screen.Browse -> BrowseScreen(
                        kind = current.kind,
                        items = browseItems,
                        onOpenTitle = { summary -> go(Screen.Detail(summary.id)) },
                        onBack = { go(Screen.Home) },
                        focusId = returnFocusId,
                        onFocusHandled = { returnFocusId = null },
                        requestInitialFocus = contentFocusIntent,
                        onInitialFocusHandled = { contentFocusIntent = false },
                    )

                    // 详情页**固定深色**，不跟随外观开关：整屏剧照靠「越往下越黑」的
                    // 渐变保证简介可读，浅色主题下白字压不住浅底，反向做一套白渐变会
                    // 把剧照糊成一片。这里直接套一层深色主题，进页面时整棵树重建一次。
                    is Screen.Detail -> ElevenTheme(dark = true) {
                        // 详情页要用服务器名填「媒体来源」那一行，先把实体取出来算一次
                        val detailEntry = repo.entry(current.entryId)
                        DetailScreen(
                            entry = detailEntry,
                            record = playbackByEntry[current.entryId],
                            // 条目里的文件属于哪台服务器：取第一个文件的 serverId 反查名字。
                            // 找不到就传 null，面板那一行直接不出现，不写「未知来源」
                            serverName = detailEntry?.files?.firstOrNull()?.serverId
                                ?.let { id -> servers.firstOrNull { it.id == id }?.name },
                            onBack = { stack = stack.dropLast(1) },
                            onPlay = { entry, file -> onPlayFile(entry, file) },
                            onToggleWatched = { entry, file, watched ->
                                repo.setWatched(entry.id, file, watched)
                            },
                            onRematch = { openRematch(current.entryId) },
                            onOpenArtwork = { openArtwork(current.entryId) },
                            onOpenGenre = { genre ->
                                val source = repo.entry(current.entryId)
                                collectionGroupMovies = source?.kind == MediaKind.MOVIE
                                go(Screen.Collection(label = genre, genre = genre))
                            },
                            onOpenCast = { name ->
                                val source = repo.entry(current.entryId)
                                collectionGroupMovies = source?.kind == MediaKind.MOVIE
                                go(Screen.Collection(label = name, person = name))
                            },
                        )
                    }

                    is Screen.Collection -> CollectionScreen(
                        label = current.label,
                        kindLabel = if (current.person != null) {
                            stringResource(R.string.collection_kind_person)
                        } else {
                            stringResource(R.string.collection_kind_genre)
                        },
                        movieItems = collectionMovies,
                        seriesItems = collectionSeries,
                        initialMovies = collectionGroupMovies,
                        onOpenTitle = { summary -> go(Screen.Detail(summary.id)) },
                        onBack = { stack = stack.dropLast(1) },
                        focusId = returnFocusId,
                        onFocusHandled = { returnFocusId = null },
                        onGroupChange = { collectionGroupMovies = it },
                    )

                    Screen.Franchises -> FranchiseScreen(
                        franchises = franchiseList,
                        onOpenFranchise = { name -> go(Screen.FranchiseDetail(name)) },
                        onBack = { go(Screen.Home) },
                        focusId = franchiseReturnFocusId,
                        onFocusHandled = { franchiseReturnFocusId = null },
                    )

                    is Screen.FranchiseDetail -> {
                        val franchiseInfo = franchiseList.firstOrNull { it.name == current.name }
                        FranchiseDetailScreen(
                            name = current.name,
                            count = franchiseDetailItems.size,
                            items = franchiseDetailItems,
                            onOpenTitle = { summary -> go(Screen.Detail(summary.id)) },
                            // 退回到系列列表页要保留焦点（入栈时记的 "franchise::xxx"），
                            // 走 go(Franchises) 会重置栈并清空 returnFocusId，焦点就掉到顶部菜单
                            onBack = { stack = stack.dropLast(1) },
                            focusId = returnFocusId,
                            onFocusHandled = { returnFocusId = null },
                            posterLocked = franchiseInfo?.posterLocked == true,
                            onOpenArtwork = { openFranchiseArtwork(current.name) },
                        )
                    }

                    Screen.Search -> SearchScreen(
                        entries = library.entries,
                        playback = playback,
                        onOpenTitle = { summary -> go(Screen.Detail(summary.id)) },
                    )

                    Screen.Live -> LiveScreen(
                        repo = repo,
                        onPlayChannel = { channel ->
                            context.startActivity(
                                PlayerActivity.intentLive(
                                    context = context,
                                    uri = channel.url,
                                    name = channel.name,
                                ),
                            )
                        },
                    )

                    Screen.Unmatched -> UnmatchedScreen(
                        entries = unmatchedEntries,
                        reasons = scrapeFailures,
                        scraping = scrapeJob.status == JobStatus.Running,
                        onOpenEntry = { entryId -> go(Screen.Detail(entryId)) },
                        onRematch = { entryId -> openRematch(entryId) },
                        onRescrape = { entryId -> scope.launch { repo.scrapeOne(entryId) } },
                        onRescrapeAll = { scope.launch { repo.scrapeAll(false) } },
                        onBack = { stack = stack.dropLast(1) },
                    )

                    Screen.Settings -> SettingsScreen(
                        servers = servers,
                        settings = settings,
                        entryCount = library.entries.size,
                        scrapedCount = library.entries.count { it.scraped },
                        onOpenSection = { id ->
                            // 记下「从哪张卡进来的」，返回首页时把焦点还给它
                            settingsReturnFocusId = id
                            go(Screen.SettingsSection(id))
                        },
                        focusId = settingsReturnFocusId,
                        onFocusHandled = { settingsReturnFocusId = null },
                    )

                    is Screen.SettingsSection -> SettingsSectionScreen(
                        sectionId = current.id,
                        servers = servers,
                        settings = settings,
                        scanJob = scanJob,
                        scrapeJob = scrapeJob,
                        libraryStorageFault = libraryStorageFault,
                        entryCount = library.entries.size,
                        scrapedCount = library.entries.count { it.scraped },
                        libraryHealth = libraryHealth,
                        storageHealth = storageHealth,
                        playerFailure = playerFailure,
                        onOpenSubSection = { id -> go(Screen.SettingsSection(id)) },
                        onOpenEntry = { entryId -> go(Screen.Detail(entryId)) },
                        unmatchedCount = unmatchedEntries.size,
                        onOpenUnmatched = { go(Screen.Unmatched) },
                        onTest = { server, countHealth -> repo.testServer(server, countHealth) },
                        onMeasureThroughput = { server -> repo.measureThroughput(server) },
                        onSaveServer = { server -> scope.launch { repo.saveServer(server) } },
                        onDeleteServer = { id -> scope.launch { repo.deleteServer(id) } },
                        onMoveServer = { id, delta ->
                            scope.launch { repo.moveServer(id, delta) }
                        },
                        onScan = { startScan() },
                        onStopScan = { stopScan() },
                        onFullScan = { startScan(forceFull = true) },
                        onScrapeAll = { force -> scope.launch { repo.scrapeAll(force) } },
                        onClearScraped = { scope.launch { repo.clearScraped() } },
                        onExportNfo = { repo.exportNfo() },
                        onDiagnose = {
                            com.eleventv.tv.data.scrape.ScrapeDiagnostics.run(settings)
                        },
                        onDiagnosePlayer = {
                            com.eleventv.tv.ui.player.PlayerCompat.analyze(
                                com.eleventv.tv.ui.player.PlayerCompatProbe.probeCached(context),
                                settings.decoder,
                            )
                        },
                        onUpdateSettings = { transform -> scope.launch { repo.updateSettings(transform) } },
                        onListBackups = { repo.listBackups() },
                        onExportBackup = { stamp -> repo.exportBackup(stamp) },
                        onInspectBackup = { name -> repo.inspectBackup(name) },
                        onRestoreBackup = { name -> repo.restoreBackup(name) },
                        onDeleteBackup = { name -> repo.deleteBackup(name) },
                        // 切语言（规范方案）：只落盘，不 recreate：新的语言在 AppRoot 根部
                        // 包成一份 Resources 提供给 LocalResources，settings 一变这棵树就
                        // 重组、stringResource 直接取新文案。整页无闪断、不弹回首页、
                        // 首页预览也不用重新起播。落盘只为了下次冷启动
                        // attachBaseContext 能读到（那条路仍按规范走）。
                        onUiLanguageChange = { lang ->
                            if (lang != settings.uiLanguage) {
                                scope.launch { repo.updateSettings { it.copy(uiLanguage = lang) } }
                            }
                        },
                        backupDir = repo.backupDir(),
                        onBack = { stack = stack.dropLast(1) },
                    )
                }
            }
        }

        if (current != Screen.Onboarding) {
            KeyHintBar(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth(),
            )
        }

        if (confirmExit) {
            ConfirmDialog(
                title = stringResource(R.string.app_exit_title),
                text = stringResource(R.string.app_exit_text),
                confirmLabel = stringResource(R.string.player_exit),
                // 默认焦点在「取消」：误触返回键之后随手再按一下 OK，也只是关掉这个弹窗
                focusConfirmByDefault = false,
                onConfirm = {
                    confirmExit = false
                    onExitApp()
                },
                onDismiss = { confirmExit = false },
            )
        }

        rematchFor?.let { rematchTarget ->
            val rematchEntry = repo.entry(rematchTarget.entryId)
            if (rematchEntry != null) {
                RematchDialog(
                    entry = rematchEntry,
                    candidates = rematchCandidates,
                    loading = rematchLoading,
                    onPick = { hit -> pickRematch(rematchTarget.entryId, hit) },
                    onDismiss = { closeRematch() },
                    onSearchKeyword = { kw -> searchRematch(rematchTarget.entryId, kw) },
                    onRefresh = { openRematch(rematchTarget.entryId) },
                    onUnlock = { unlockRematch(rematchTarget.entryId) },
                )
            }
        }

        artworkFor?.let { artworkEntryId ->
            val artworkEntry = repo.entry(artworkEntryId)
            if (artworkEntry != null) {
                ArtworkDialog(
                    entry = artworkEntry,
                    candidates = artworkCandidates,
                    loading = artworkLoading,
                    onChoose = { kind, url -> chooseArtwork(artworkEntryId, kind, url) },
                    onRetry = { startArtworkFetch(artworkEntryId) },
                    onDismiss = { closeArtwork() },
                    stillFileId = artworkStillFileId,
                    stillCandidates = artworkStillCandidates,
                    stillLoading = artworkStillLoading,
                    onSelectStillFile = { fileId -> selectArtworkStill(artworkEntryId, fileId) },
                    onChooseStill = { fileId, url -> chooseArtworkStill(artworkEntryId, fileId, url) },
                    onRetryStill = {
                        artworkStillFileId?.let { fileId -> startStillFetch(artworkEntryId, fileId) }
                    },
                )
            }
        }

        franchiseArtworkFor?.let { franchiseName ->
            FranchiseArtworkDialog(
                name = franchiseName,
                candidates = franchiseArtworkCandidates,
                loading = franchiseArtworkLoading,
                onChoose = { url -> chooseFranchisePoster(franchiseName, url) },
                onRetry = { startFranchiseArtworkFetch(franchiseName) },
                onDismiss = { closeFranchiseArtwork() },
            )
        }
        }
    }
}

/**
 * 同标签海报墙的取数入口：类型标签和演员共用一条路径。
 *
 * 名字（而不是 TMDB 人物 id）作为筛选键：剧集与电影分属两套 credits，
 * 同一个人在两边的 id 可能不同，但名字是稳定的。
 */
private fun ElevenRepository.titlesOfCollection(
    filter: Screen.Collection,
    moviesOnly: Boolean,
): List<LibraryEntry> {
    filter.person?.let { return titlesOfCast(it, moviesOnly) }
    filter.genre?.let { return titlesOfGenre(it, moviesOnly) }
    return emptyList()
}

/**
 * 把「条目列表 + 播放记录索引」映射成页面用的 [TitleSummary] 列表。
 *
 * `remember` 的 key 只取本页条目对应的播放记录：播放中每 15 秒写一次进度时，
 * 其他条目的记录变了这串内容也不变（列表按值比较），remember 命中、不重算整页摘要。
 */
@Composable
private fun rememberSummaries(
    entries: List<LibraryEntry>,
    playbackByEntry: Map<String, PlaybackRecord>,
): List<TitleSummary> {
    val records = entries.mapNotNull { playbackByEntry[it.id] }
    return remember(entries, records) {
        val byId = records.associateBy { it.entryId }
        entries.map { entry -> entry.toSummary(byId[entry.id]) }
    }
}

// 注：这里原来有个 Context.findActivity()，只为「切语言时 recreate()」服务。
// 切语言改成就地换 LocalResources 之后不再需要重建 Activity，函数已删除。
// 若将来真需要拿 Activity（弹系统对话框、requestPermissions 之类），
// 记得剥壳要「边剥边判」：撞到 Activity 立刻返回；剥到最内层只会拿到 Application。
