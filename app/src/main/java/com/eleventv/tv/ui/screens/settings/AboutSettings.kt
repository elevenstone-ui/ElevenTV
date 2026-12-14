package com.eleventv.tv.ui.screens.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.eleventv.tv.BuildConfig
import com.eleventv.tv.R
import com.eleventv.tv.ui.components.BrandLogo
import com.eleventv.tv.ui.components.BrandWordmark
import com.eleventv.tv.ui.components.InfoRow
import com.eleventv.tv.ui.components.SettingsCard
import com.eleventv.tv.ui.components.TvText
import com.eleventv.tv.ui.components.VSpace
import com.eleventv.tv.ui.design.C
import com.eleventv.tv.ui.design.D
import com.eleventv.tv.ui.design.T
import com.eleventv.tv.ui.design.focusRing

/**
 * 关于 ElevenTV（规范 3.6 第 7 类）。
 *
 * 数据来源声明**不是客套话**：TMDB 的 API 条款要求必须写明「产品使用了 TMDB API，
 * 但未获得 TMDB 认可或认证」，Fanart.tv 同样要求署名。删掉这两行等于违反条款，
 * 而条款被判定违规的后果就是 key 被封、整个刮削直接失效。
 */
@Composable
fun AboutSettings(onBack: () -> Unit) {
    SettingsSectionScaffold(
        title = stringResource(R.string.settings_cat_about),
        onBack = onBack,
    ) {
        item("about") {
            SettingsCard(
                title = stringResource(R.string.settings_cat_about),
                // 卡片内部全是纯展示文本——一个可聚焦节点都没有。TV 上滚动靠焦点
                // bringIntoView：焦点到不了这张卡片，按 ↓ 就停在上一个控件，卡片下半截
                // 永远进不了可视区。focusRing(onClick = null) 只接收焦点、不响应 OK，
                // 让整张卡片成为焦点目标，按 ↓ 时把整卡带进视野。
                modifier = Modifier.focusRing(
                    onClick = null,
                    shape = RoundedCornerShape(12.dp),
                ),
            ) {
                // 标志与字标同样是 3:2 的组合：28dp 标志 → 18.7sp 字标、7dp 间距。
                // 间距不能用 D.Xl：它是内容间距，不是图形与字标的关系值。
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(D.lockGap(D.LogoMarkAbout)),
                ) {
                    BrandLogo(showWordmark = false, markSize = D.LogoMarkAbout)
                    Column {
                        BrandWordmark(D.LogoMarkAbout)
                        TvText(
                            text = stringResource(
                                R.string.settings_about_version_fmt,
                                BuildConfig.VERSION_NAME,
                                BuildConfig.BUILD_STAMP,
                            ),
                            style = T.Caption,
                            color = C.Text3,
                        )
                    }
                }
                VSpace(D.Lg)
                TvText(
                    text = stringResource(R.string.settings_about_intro),
                    style = T.Body2,
                    color = C.Text2,
                )

                VSpace(D.Xl)
                TvText(
                    stringResource(R.string.settings_about_sources),
                    style = T.Label,
                    color = C.Text3,
                )
                VSpace(D.Xs)
                // 条款要求的署名不允许省略：TvText 默认 overflow=Ellipsis，
                // 一旦限行数就会把末尾截掉，宽屏看似够用，遇到大字体/窄屏/过扫描就露馅。
                InfoRow(
                    label = "TMDB",
                    value = stringResource(R.string.settings_about_tmdb_desc),
                    valueMaxLines = Int.MAX_VALUE,
                )
                InfoRow(
                    label = "Fanart.tv",
                    value = stringResource(R.string.settings_about_fanart_desc),
                    valueMaxLines = Int.MAX_VALUE,
                )
                VSpace(D.Xs)
                TvText(
                    // TMDB 品牌规范里指定的原句，保留英文原文便于对照，且不设行数上限
                    text = stringResource(R.string.settings_about_tmdb_legal),
                    style = T.Caption,
                    color = C.Text3,
                )
            }
        }
    }
}
