package com.eleventv.tv.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.eleventv.tv.R
import com.eleventv.tv.data.model.StorageProtocol
import com.eleventv.tv.ui.design.C
import com.eleventv.tv.ui.design.D
import com.eleventv.tv.ui.design.T
import com.eleventv.tv.ui.design.focusBorder
import com.eleventv.tv.ui.design.focusRing
import com.eleventv.tv.ui.design.glassBorder

/**
 * 单行输入框。
 *
 * TV 上没有触摸，输入靠系统输入法（遥控器方向键选字母）。所以：
 * 获得焦点时主动唤起 IME，失焦不动——避免弹窗关闭后 IME 还挂在那里挡画面。
 */
@Composable
fun TvTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    label: String? = null,
    placeholder: String = "",
    password: Boolean = false,
    numberOnly: Boolean = false,
    imeAction: ImeAction = ImeAction.Next,
    onSubmit: () -> Unit = {},
    /**
     * 按「上」时的逃生出口。
     *
     * TV 上输入框拿到焦点时 IME 面板是开着的，`moveFocus(Up)` 只在 IME 的
     * 可聚焦区域内搜索——屏幕顶部的标签/按钮不在其中，于是焦点被锁死在
     * 输入框。传入一个指向上方元素的 [FocusRequester]，按「上」时改为
     * 清焦点 + 显式 requestFocus（显式请求不受 IME 区域限制，同时收起键盘）。
     * 不传则维持原 `moveFocus` 行为。
     */
    upFocusRequester: FocusRequester? = null,
    /**
     * 焦点实际持有者的请求器，挂在内部 BasicTextField 上（不是外层 Box）。
     * 搜索页把顶部菜单的内容入口挂到这里，让菜单↓落在输入框而非海报卡。
     */
    focusRequester: FocusRequester? = null,
    /**
     * 按↑时直接执行的动作，优先于 [upFocusRequester]。
     * 搜索页用它把焦点交还顶部菜单——IME 开着时 moveFocus(Up) 搜不到被遮住的菜单项。
     */
    onUp: (() -> Unit)? = null,
    /**
     * 按↓时的逃生出口，挂在下方第一个可聚焦项上。
     * 与 [upFocusRequester] 同理：IME 打开时 moveFocus(Down) 只在键盘区域内搜索，
     * 屏幕下方的筛选 chip 不在其中，焦点会被锁死在输入框——显式 requestFocus 不受此限。
     */
    downFocusRequester: FocusRequester? = null,
) {
    var focused by remember { mutableStateOf(false) }
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    val shape = RoundedCornerShape(D.RadiusField)

    Column(modifier = modifier) {
        label?.let {
            TvText(it, style = T.Caption, color = C.Text2, maxLines = 1)
            VSpace(D.Xs)
        }

        Box(
            contentAlignment = Alignment.CenterStart,
            modifier = Modifier
                .fillMaxWidth()
                .height(40.dp)
                .background(if (focused) C.Ink3 else C.Glass, shape)
                .glassBorder(if (focused) C.StrokeGlass else C.StrokeHairline, 1f, shape)
                // 焦点由内部的 BasicTextField 持有，这里只负责画框：
                // 父节点的 onFocusChanged 会收到子节点获得焦点的事件
                .focusBorder(focused, shape)
                // 方向键上下必须由这里「截」下来交给焦点系统。
                //
                // BasicTextField 自己处理方向键（移动光标），单行输入框里按「下」既不移动光标
                // 也不会把事件还回去——焦点被永久锁在输入框里，下面的按钮永远选不到。
                // 这是 TV 端 Compose 输入框的经典坑，弹窗里表现得最明显：
                // 用户填完「显示名称」就再也下不去了。
                // 用 onPreviewKeyEvent 才能抢在 BasicTextField 之前拿到事件；
                // 左右键保持默认（编辑时需要移动光标）。
                .onPreviewKeyEvent { e ->
                    if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    // 按「上」且给了逃生出口：moveFocus 在 IME 面板开着时搜不到被遮住的
                    // 顶部元素，改为直接 requestFocus（不走 moveFocus 的方向搜索）。
                    // 不能先 clearFocus：清空会让焦点树先回落到默认焦点（首页）闪一帧，
                    // requestFocus 才把焦点拉回标签行——表现就是「先到首页、再按下才到标签」。
                    // 直接从输入框 requestFocus，焦点原子转移，无中间帧。
                    if (e.key == Key.DirectionUp) {
                        onUp?.let {
                            keyboard?.hide()
                            it()
                            return@onPreviewKeyEvent true
                        }
                        upFocusRequester?.let { req ->
                            keyboard?.hide()
                            // 直接从输入框把焦点原子转移到 chip。不要先 clearFocus——
                            // 清空会让焦点树先回落到默认焦点（首页）闪一帧，requestFocus 才拉回来，
                            // 表现就是「先跑到首页、再按下才到标签」。
                            req.requestFocus()
                            return@onPreviewKeyEvent true
                        }
                    }
                    if (e.key == Key.DirectionDown) {
                        downFocusRequester?.let { req ->
                            keyboard?.hide()
                            req.requestFocus()
                            return@onPreviewKeyEvent true
                        }
                    }
                    val direction = when (e.key) {
                        Key.DirectionDown -> FocusDirection.Down
                        Key.DirectionUp -> FocusDirection.Up
                        else -> return@onPreviewKeyEvent false
                    }
                    val moved = focusManager.moveFocus(direction)
                    if (moved) keyboard?.hide()
                    moved
                }
                .onFocusChanged {
                    // 必须用 hasFocus 而不是 isFocused：这个 Box 自身没有焦点目标，
                    // 子节点（BasicTextField）拿到焦点时它只会变成 hasFocus。
                    // 用 isFocused 的话永远是 false —— 聚焦态不亮，键盘也不会弹出来。
                    focused = it.hasFocus
                    if (it.hasFocus) keyboard?.show()
                }
                .padding(horizontal = D.Lg),
        ) {
            if (value.isEmpty()) {
                TvText(placeholder, style = T.Body2, color = C.Text3, maxLines = 1)
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                textStyle = T.Body2.copy(color = C.Text1),
                cursorBrush = SolidColor(C.Mint),
                visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
                keyboardOptions = KeyboardOptions(
                    keyboardType = if (numberOnly) KeyboardType.Number else KeyboardType.Text,
                    imeAction = imeAction,
                ),
                keyboardActions = KeyboardActions(onDone = { onSubmit() }, onNext = { onSubmit() }),
                // requester 必须挂在真正持有焦点的 BasicTextField 上；挂外层 Box 会 requestFocus 失败
                modifier = Modifier
                    .fillMaxWidth()
                    .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier),
            )
        }
    }
}

/**
 * 整行开关。
 *
 * label 与开关在**同一个可聚焦区域**，聚焦时整行高亮——不是只有那个小拨杆能按。
 * 开关图形自绘：Material 的 Switch 在 TV 上 32dp 偏小，且水波纹会与焦点环打架。
 */
@Composable
fun ToggleRow(
    label: String,
    description: String?,
    checked: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
    /**
     * 是否可操作。
     *
     * `false` 时标签降到弱字色、描述再压一档透明度、开关轨道调淡，按下不触发 [onToggle]。
     * 用在「这一项此刻不起作用」的场景（例如刮削语言不是中文时的「优先中文标题」）——
     * 开关还是开着的，但要让用户看得出它现在不管用，而不是按一下发现没反应。
     *
     * **刻意仍然可聚焦**：不能把 `enabled = false` 传给 [focusRing]，那会连 clickable
     * 的焦点节点一起关掉，遥控器按「下」直接跳过这一行（焦点黑洞），上下移动的手感就断了。
     * 焦点环照画、焦点音照响，只是按下没有动作——用户能停在这里读到「为什么现在不生效」。
     */
    enabled: Boolean = true,
) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(D.RadiusPoster)

    // 禁用态配色：标签从主字色退到弱字色；描述本来就是弱字色，再压一档透明度，
    // 让「整行不管用」在视觉上成立。不用整体 alpha 修饰符——那会连焦点环一起变淡。
    val labelColor = if (enabled) C.Text1 else C.Text3
    val descColor = if (enabled) C.Text3 else C.Text3.copy(alpha = 0.7f)

    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .fillMaxWidth()
            .height(if (description.isNullOrBlank()) 44.dp else 52.dp)
            .background(if (focused) C.Glass else Color.Transparent, shape)
            // onFocusChanged 必须在 focusRing **之前**：focusRing 内部会把
            // clickable + onFocusChanged 串成焦点链，挂在其后就在焦点目标内侧，
            // 收不到事件 —— 表现是白环正常但整行底色高亮永远不出现
            .onFocusChanged { focused = it.hasFocus }
            // 点击拦在 lambda 里而不是关掉 focusRing 的 enabled：见上面的 enabled 说明
            .focusRing(onClick = { if (enabled) onToggle() }, scale = 1.0f, shape = shape)
            .padding(horizontal = D.Lg),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            TvText(label, style = T.Body2, color = labelColor, maxLines = 1)
            description?.takeIf { it.isNotBlank() }?.let {
                TvText(it, style = T.Caption, color = descColor, maxLines = 1)
            }
        }
        SwitchTrack(checked, enabled = enabled)
    }
}

/**
 * 自绘开关轨道：24×13dp，滑块 10dp
 *
 * @param enabled 关掉时轨道调淡、滑块退到弱字色。**不隐藏勾选状态**：开关还开着这件事
 *   仍然要看得出来（只是「现在不起作用」），画成灰轨会让用户以为设置被重置了。
 */
@Composable
fun SwitchTrack(checked: Boolean, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val trackColor = when {
        // 开着但不可用：保留主色但压到四成，读起来是「开着的，但现在是灰的」
        checked && !enabled -> C.Brand.copy(alpha = 0.40f)
        checked -> C.Brand
        // 关闭态轨道：深色下是白 16% 的提亮，浅色下必须换成灰面，
        // 写死 Color.White 的 alpha 在浅底上等于没有（开关会消失）
        else -> C.Ink3
    }
    val knobColor = when {
        !enabled -> C.Text3
        checked -> C.Text1
        else -> C.Text2
    }
    Box(
        modifier = modifier
            .size(D.SwitchTrackW, D.SwitchTrackH)
            .background(trackColor, CircleShape),
        contentAlignment = if (checked) Alignment.CenterEnd else Alignment.CenterStart,
    ) {
        Box(
            modifier = Modifier
                .padding(horizontal = 1.5.dp)
                .size(D.SwitchKnob)
                .background(knobColor, CircleShape),
        )
    }
}

/**
 * 单选行：2–6 个选项横向铺开，选中段白底黑字。
 *
 * 再多或文案过长时应该改用列表，这里不做自动降级——调用方决定。
 * （6 个两字选项约 300dp，放进设置卡片仍留得下半屏，不会把左侧标题挤没。）
 */
@Composable
fun ChoiceRow(
    label: String,
    options: List<Pair<String, String>>,
    selectedId: String,
    onSelect: (String) -> Unit,
    modifier: Modifier = Modifier,
    /**
     * 给每个选项 chip 挂焦点相关 modifier（如 FocusRequester + onFocusChanged）。
     * 焦点目标在 chip 上而非外层 Row，外层 modifier 收不到 isFocused，故单独开口子。
     * 参数为该选项的 id。
     */
    chipFocusModifier: (String) -> Modifier = { Modifier },
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .fillMaxWidth()
            .height(48.dp)
            .padding(horizontal = D.Lg),
    ) {
        TvText(label, style = T.Body2, color = C.Text1, modifier = Modifier.weight(1f), maxLines = 1)

        Row(horizontalArrangement = Arrangement.spacedBy(D.Sm)) {
            options.forEach { (id, text) ->
                val selected = id == selectedId
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .height(D.ChipH)
                        .background(if (selected) C.Text1 else C.Glass, CircleShape)
                        .then(chipFocusModifier(id))
                        .focusRing(
                            onClick = { onSelect(id) },
                            scale = 1.0f,
                            shape = CircleShape,
                            // 选中项底色是文字色（深色下近白、浅色下近黑），白环看不见，
                            // 光晕保持 2dp；内环改用页底色——两套主题下都与选中底色高对比，
                            // 焦点落在「当前选中」这一项时才不会像没有焦点。
                            ring = if (selected) C.Ink0 else null,
                            glow = D.FocusGlowInverted,
                        )
                        .padding(horizontal = D.ChipPadH),
                ) {
                    TvText(
                        text = text,
                        style = T.Caption.copy(fontWeight = if (selected) FontWeight(700) else FontWeight(400)),
                        color = if (selected) C.Ink0 else C.Text2,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

/**
 * 字幕样式预览。
 *
 * 字号只能在「真实尺寸」下判断：设置页里一行字看着够大，坐到三米外完全不是那么回事，
 * 于是每次都得进播放页试、退出来改。这里按播放页**完全相同**的算法画两句样品
 * （Subtitle × 倍数、行高同步缩放、底衬不透明度），看到的就是电视上会看到的。
 *
 * 两句而不是一句：行距是「小字号刚好、大字号叠字」的翻车点，一行样品看不出来。
 */
@Composable
fun SubtitlePreview(
    scale: Float,
    bgAlpha: Float,
    /** 两句样品文案。由调用方传资源串——组件里不允许硬编码中英文 */
    lines: List<String>,
    modifier: Modifier = Modifier,
) {
    // 与 PlayerScreen.SubtitleLayer 同一个基准令牌，改那边记得同步这里
    val base = T.Subtitle
    // 与 PlayerScreen.SubtitleLayer 保持一致（含行高缩放），改那边记得同步这里
    val style = base.copy(
        fontSize = base.fontSize * scale,
        lineHeight = base.lineHeight * scale,
    )
    val ratio = if (scale == scale.toInt().toFloat()) "${scale.toInt()}×" else "${scale}×"

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(148.dp)
            // 先裁再画底：字号调到最大时文字会顶到边框，溢出会在卡片上留下字影
            .clip(RoundedCornerShape(10.dp))
            .background(Color(0xFF0B0D10)),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(bottom = 14.dp),
        ) {
            lines.forEach { line ->
                Box(
                    modifier = Modifier
                        .padding(vertical = 1.dp)
                        .background(Color.Black.copy(alpha = bgAlpha), RoundedCornerShape(4.dp))
                        .padding(horizontal = D.Md, vertical = 3.dp),
                ) {
                    TvText(text = line, style = style, color = Color.White, textAlign = TextAlign.Center)
                }
            }
        }
        TvText(
            text = ratio,
            style = T.Caption,
            color = C.Text3,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(horizontal = D.Lg, vertical = D.Md),
        )
    }
}

/** 只读信息行（版本号、路径之类） */
@Composable
fun InfoRow(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    /** 默认 2 行是给「版本号 / 路径」这类短信息留的；条款声明类文本应传 Int.MAX_VALUE */
    valueMaxLines: Int = 2,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = D.Lg, vertical = D.Sm),
    ) {
        TvText(label, style = T.Body2, color = C.Text2, modifier = Modifier.width(160.dp), maxLines = 1)
        TvText(value, style = T.Body2, color = C.Text1, modifier = Modifier.weight(1f), maxLines = valueMaxLines)
    }
}

/** 分区卡片：标题 + 内容，设置页统一用它 */
@Composable
fun SettingsCard(
    title: String,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(C.Ink1, RoundedCornerShape(12.dp))
            .padding(D.X2l),
    ) {
        TvText(title, style = T.Title2, color = C.Text1)
        VSpace(D.Lg)
        content()
    }
}

/**
 * 协议选择。
 *
 * TV 上没有下拉框的习惯：遥控器在一排选项里左右移动比「弹出再选择」少两步，
 * 所以用两颗按钮，选中态直接换主色。
 */
@Composable
fun ProtocolPicker(
    selected: StorageProtocol,
    onSelect: (StorageProtocol) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(D.Lg),
    ) {
        TvText(
            text = stringResource(R.string.protocol_label),
            style = T.Body2,
            color = C.Text2,
            // widthIn 而不是 width：中文「协议」两字 56dp 够，英文 Protocol 会被裁成「Proto…」
            modifier = Modifier.widthIn(min = 56.dp),
            maxLines = 1,
        )
        StorageProtocol.entries.forEach { p ->
            TvButton(
                onClick = { onSelect(p) },
                // 「本地」按界面语言显示，其余协议名是品牌名不翻译（2.4.16）
                label = if (p == StorageProtocol.LOCAL) {
                    stringResource(R.string.protocol_local)
                } else {
                    p.label
                },
                variant = if (p == selected) TvButtonVariant.Primary else TvButtonVariant.Ghost,
            )
        }
        TvText(
            text = when (selected) {
                StorageProtocol.SMB -> stringResource(
                    R.string.protocol_port_fmt,
                    StorageProtocol.SMB.defaultPort,
                )
                StorageProtocol.WEBDAV -> stringResource(
                    R.string.protocol_port_webdav_fmt,
                    StorageProtocol.WEBDAV.defaultPort,
                )
                StorageProtocol.NFS -> stringResource(
                    R.string.protocol_port_nfs_fmt,
                    StorageProtocol.NFS.defaultPort,
                )
                StorageProtocol.LOCAL -> stringResource(R.string.protocol_local_hint)
            },
            style = T.Caption,
            color = C.Text3,
            maxLines = 1,
        )
    }
}
