package com.eleventv.tv.ui

/**
 * 首页内部落点的决策规则（纯函数，无 Compose、无副作用）。
 *
 * ## 为什么单独有一个
 *
 * [FocusRules] 管的是「页面 → 顶部菜单标签 / 返回键两级」，属于路由层的事。
 * 首页在 2.2 多了主视觉轮播之后，落点维度变多了三样：库是不是空的、有没有主视觉、
 * 主视觉当前停在第几页。这些判断 2.2 开发期间全写成了内联的 `if + requestFocus +
 * scrollToItem`，散在 HomeScreen、App、HeroBanner 三处，一句注释都说不清先滚还是先聚焦。
 *
 * 代价是实打实付过的：决策不可测，只能上真机逐键试，而电视 adb 的丢键率又高，
 * 试出来的结论本身就不可信，于是同一个问题反复复现（翻页后焦点回不去、返回后下不去、
 * 聚焦把主视觉顶出屏幕把加高部分滚没）。
 *
 * 抽出来之后，UI 层只剩一个执行器 [com.eleventv.tv.ui.screens.landHomeEntry]，
 * 所有「该落哪、要不要滚回顶部」都在这里被单测钉住。
 */
object HomeFocusRules {

    /**
     * 首页内容区该把焦点交给谁。
     *
     * 顺序不能换，三条规则的优先级是踩出来的：
     * 1. 库空时必须先给空态按钮。此时既没有主视觉也没有行，去请求内容入口只会失败，
     *    焦点退回组合里最靠前的元素（顶部菜单），表现为「打开应用焦点在首页标签上」。
     * 2. 有主视觉就给主按钮。这是「打开就能开始看」的第一落点，也是菜单↓的目标。
     * 3. 没主视觉（库里没刮到背景图）才退回首行首卡。
     *
     * 空态和主按钮共用同一个 requester（[com.eleventv.tv.ui.NavFocusState.contentEntry]），
     * 所以菜单↓那条路不用知道自己是落在按钮还是空态上，请求同一个节点即可。
     *
     * @param emptyActionAvailable 空态页上是否有可聚焦的主按钮（有服务器没内容、扫描中、扫描失败都算）
     * @param heroCount 主视觉条数
     */
    fun entry(emptyActionAvailable: Boolean, heroCount: Int): HomeEntry = when {
        emptyActionAvailable -> HomeEntry.EMPTY_ACTION
        heroCount > 0 -> HomeEntry.HERO_ACTION
        else -> HomeEntry.NAV_CONTENT
    }

    /**
     * 首页首行按↑该去哪。
     *
     * 有主视觉回主按钮，没有就把焦点还给顶部菜单当前标签。
     * 注意这里**不**退回 [HomeEntry.NAV_CONTENT]：内容入口挂在首行首卡上，从首行按↑
     * 再落回首行首卡就是原地不动，属于把按键吃掉。
     */
    fun upFromFirstRow(heroCount: Int): HomeEntry =
        if (heroCount > 0) HomeEntry.HERO_ACTION else HomeEntry.NAV_TAB

    /**
     * 主视觉左右翻页的目标页（越界回绕，首尾相接）。
     *
     * @param current 当前页，来自 `mutableStateOf` 而不是上一帧的组合值——连续快按时
     *   用组合值会两次都算到同一个目标，只翻一页
     * @param delta -1 左 / +1 右
     * @param count 主视觉条数
     * @return 目标页；[NO_PAGE] 表示没有可翻的页（空列表或只有一条）
     */
    fun heroPage(current: Int, delta: Int, count: Int): Int = when {
        count <= 0 -> NO_PAGE
        count == 1 -> NO_PAGE
        else -> ((current + delta) % count + count) % count
    }

    /**
     * 按 entryId 找它在主视觉里的页码，用于从详情页返回时定位。
     *
     * @return 页码；[NO_PAGE] 表示这部片不在主视觉上（此时交给行去恢复）
     */
    fun heroIndexFor(heroIds: List<String>, id: String?): Int =
        if (id == null) NO_PAGE else heroIds.indexOf(id)

    /**
     * 行在首页 LazyColumn 里的 item 序号。
     *
     * 主视觉是第 0 项，有主视觉时行要整体后移一位。2.1 时代首页没有主视觉，
     * 这个偏移不存在，所以「行下标直接用」的写法在这里会滚到上一行。
     *
     * @return 序号；[NO_PAGE] 表示这一行不存在
     */
    fun rowItemIndex(rowIndex: Int, heroCount: Int): Int =
        if (rowIndex < 0) NO_PAGE else rowIndex + if (heroCount > 0) 1 else 0

    /**
     * 焦点落到这个目标之后，是否要把竖向滚动拉回顶部。
     *
     * 只有落主视觉主按钮时才拉。原因：Compose 的 bringIntoView 会把聚焦的按钮送到
     * 视口里「舒服的位置」（1080p 上大约 y=823dp），主视觉 360dp 的顶部就被推出屏幕，
     * 加高的那 72dp 等于白加，用户看着像「高度没变」。
     *
     * 主按钮在 360dp 下本来就在视口内，滚到顶部不会让它离开视口，所以这条恒成立。
     * 空态和内容入口所在的位置本身就在页首，不需要也不应该拉。
     */
    fun landingScrollsToTop(target: HomeEntry): Boolean = target == HomeEntry.HERO_ACTION

    /**
     * 返回键把焦点还给顶部菜单之后，是否需要把首页竖向滚动拉回顶部。
     *
     * 必须等菜单真的拿到焦点（`navHasFocus`）再滚。早期在返回键处理里直接滚，
     * 焦点还压在卡片上，卡片的 bringIntoView 会把列表又拽回去，两边打架，
     * API 28 的电视上直接表现为「按返回什么都不动、而且再也下不去」。
     */
    fun returnScrollsToTop(screen: Screen, navHasFocus: Boolean): Boolean =
        screen == Screen.Home && navHasFocus

    /**
     * 空库扫描完成后是否需要重新执行首页落焦（B-13-2）。
     *
     * 空态页的「扫描媒体库」按钮被首次落焦后 `focusRequested` 已置 true；随后扫描中
     * 视图切到「停止扫描」进度页（该按钮未绑定入口，原焦点节点销毁），扫描完成
     * `libraryEmpty` 由 true→false 时若仍按「已落过焦」跳过，焦点就丢失了。
     * 因此空库翻成非空库这一帧必须允许重新落焦一次。
     */
    fun shouldRelandAfterScan(wasEmpty: Boolean, nowEmpty: Boolean): Boolean =
        wasEmpty && !nowEmpty

    /** 没有可去的页 / 页不存在 */
    const val NO_PAGE = -1
}

/**
 * 首页内容区的落点类型。
 *
 * [EMPTY_ACTION] 和 [HERO_ACTION] 在 DOM 上共用同一个 requester，区别只在
 * [HomeFocusRules.landingScrollsToTop]：落主视觉要滚回顶部，落空态不要。
 */
enum class HomeEntry {
    /** 空态页的主按钮（添加媒体来源 / 扫描媒体库 / 停止扫描） */
    EMPTY_ACTION,

    /** 主视觉的主按钮（播放 / 继续观看） */
    HERO_ACTION,

    /** 交给 `NavFocusState.contentEntry`：没有主视觉时它就是首行首卡 */
    NAV_CONTENT,

    /** 顶部菜单当前标签（首行按↑、且首页没有主视觉） */
    NAV_TAB,
}
