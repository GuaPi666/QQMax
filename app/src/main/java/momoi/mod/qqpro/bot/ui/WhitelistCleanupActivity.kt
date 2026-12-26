package momoi.mod.qqpro.bot.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.widget.doAfterTextChanged
import momoi.mod.qqpro.bot.WhitelistCleanup
import momoi.mod.qqpro.bot.WhitelistCleanupConfig
import momoi.mod.qqpro.lib.FILL
import momoi.mod.qqpro.lib.SwipeBackLayout
import momoi.mod.qqpro.lib.WRAP
import momoi.mod.qqpro.lib.dp
import momoi.mod.qqpro.lib.material.M3
import momoi.mod.qqpro.lib.material.M3Card
import momoi.mod.qqpro.lib.material.M3ListItem
import momoi.mod.qqpro.lib.material.M3Switch
import momoi.mod.qqpro.lib.material.expressive.Expressive
import momoi.mod.qqpro.lib.material.expressive.ExpressiveEdgeButton
import momoi.mod.qqpro.util.Utils

/**
 * 白名单清理设置页（在 设置 › 机器人 与 机器人设置 › 安全 中进入）。
 *
 * 启用后设置保留的好友/群聊，倒计时 3 次启动；第 1、2 次启动只递减计数，
 * 第 3 次启动由 [WhitelistCleanup.onLaunch] 自动清除白名单外的消息与图片。
 * 任何名单/开关改动都会重新从第 3 次开始计数，给用户反悔的余地。
 */
class WhitelistCleanupActivity : Activity() {

    private lateinit var statusCard: TextView
    private lateinit var enableSwitch: M3Switch

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setBackgroundDrawable(ColorDrawable(M3.surface))

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(M3.surface)
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(18.dp, 16.dp, 18.dp, 28.dp)
        }
        scroll.addView(column, LinearLayout.LayoutParams(FILL, WRAP))
        val swipe = SwipeBackLayout(this).apply {
            setBackgroundColor(M3.surface)
            addView(scroll, LinearLayout.LayoutParams(FILL, FILL))
            ignoreDisableSetting = true
            onSwipeBack = { finish() }
        }
        setContentView(swipe)

        column.addView(TextView(this).apply {
            text = "白名单清理"
            Expressive.centered(this, Expressive.headlineSmall)
        })
        column.addView(TextView(this).apply {
            text = "只保留名单内的会话，第 3 次启动自动清除"
            Expressive.centered(this, Expressive.bodyMedium, M3.onSurfaceVariant)
        })

        statusCard = TextView(this).apply {
            Expressive.text(this, Expressive.bodyMedium, M3.onSurface)
        }
        column.addView(M3Card(this).apply {
            contentPadding(12.dp)
            addView(statusCard)
        }, gap())

        column.addView(switchRow(
            "启用白名单清理",
            "关闭后不计数、不清理；开启即从第 3 次启动开始倒计时",
            WhitelistCleanupConfig.enabled,
        ) { on -> if (on) WhitelistCleanupConfig.arm() else WhitelistCleanupConfig.disarm() }, gap())

        column.addView(switchRow(
            "同时清除图片",
            "删除白名单外会话引用的图片文件与 QQ Max 图片缓存（默认开）",
            WhitelistCleanupConfig.includeImages,
        ) { WhitelistCleanupConfig.arm() }, gap())

        column.addView(sectionTitle("保留名单", "名单为空表示全部清除；私聊按对方 QQ 号、群聊按群号匹配"))
        column.addView(ExpressiveEdgeButton(this).apply {
            tonal()
            label("从通讯录 / 群聊选择保留名单")
            setOnClickListener {
                runCatching {
                    startActivity(Intent(this@WhitelistCleanupActivity, BotListActivity::class.java)
                        .putExtra(BotListActivity.EXTRA_CLEANUP_MODE, true))
                }.onFailure { Utils.toast(this@WhitelistCleanupActivity, "无法打开名单：${it.message}") }
            }
        }, gap())
        column.addView(textRow("保留的群号", "逗号分隔，如 123456,789012", WhitelistCleanupConfig.allowGroups), gap())
        column.addView(textRow("保留的 QQ 号", "逗号分隔，如 10001,10002", WhitelistCleanupConfig.allowUsers), gap())

        column.addView(sectionTitle("执行计划", "改动名单或点重置后，重新等待接下来的第 3 次启动"))
        column.addView(ExpressiveEdgeButton(this).apply {
            tonal()
            label("重置为第 3 次启动")
            setOnClickListener {
                WhitelistCleanupConfig.arm()
                Utils.toast(this@WhitelistCleanupActivity, "已重置：第 3 次启动时自动清除")
                refreshStatus()
            }
        }, gap())
        column.addView(ExpressiveEdgeButton(this).apply {
            label("立即清除（不可撤销）")
            setOnClickListener { confirmRunNow() }
        }, gap(12.dp))

        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    private fun refreshStatus() {
        statusCard.text = buildString {
            append(WhitelistCleanupConfig.statusText())
            val last = WhitelistCleanupConfig.lastResult.value
            if (last.isNotBlank()) append("\n上次：$last")
        }
        enableSwitch.setChecked(WhitelistCleanupConfig.enabled.value, notify = false)
    }

    private fun confirmRunNow() {
        runCatching {
            AlertDialog.Builder(this)
                .setTitle("立即清除白名单外的内容？")
                .setMessage("将清空不在保留名单内的全部会话消息与图片，不可撤销。")
                .setPositiveButton("清除") { _, _ ->
                    Utils.toast(this, "正在清除…")
                    Thread {
                        val res = WhitelistCleanup.runNow(this)
                        runOnUiThread {
                            Utils.toast(this, res, longDuration = true)
                            refreshStatus()
                        }
                    }.apply { isDaemon = true; name = "whitelist-cleanup-now" }.start()
                }
                .setNegativeButton("取消", null)
                .show()
        }.onFailure { Utils.toast(this, "无法弹出确认：${it.message}") }
    }

    // ── rows ────────────────────────────────────────────────────────────────────

    private fun sectionTitle(title: String, subtitle: String): View =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(4.dp, 14.dp, 4.dp, 4.dp)
            addView(TextView(this@WhitelistCleanupActivity).apply {
                text = title
                Expressive.text(this, Expressive.titleMedium, M3.primary)
            })
            addView(TextView(this@WhitelistCleanupActivity).apply {
                text = subtitle
                Expressive.text(this, Expressive.labelMedium, M3.hint)
            })
        }

    private fun switchRow(
        title: String,
        desc: String,
        pref: momoi.mod.qqpro.BooleanPref,
        onChanged: (Boolean) -> Unit,
    ): View {
        val item = M3ListItem(this).title(title).subtitle(desc)
        val sw = M3Switch(this).apply {
            setChecked(pref.value, notify = false)
            onChange = { on -> pref.value = on; onChanged(on); refreshStatus() }
        }
        if (pref === WhitelistCleanupConfig.enabled) enableSwitch = sw
        item.trailing(sw)
        return item
    }

    private fun textRow(title: String, desc: String, pref: momoi.mod.qqpro.StringPref): View =
        M3Card(this).apply {
            contentPadding(10.dp)
            orientation = LinearLayout.VERTICAL
            addView(TextView(this@WhitelistCleanupActivity).apply {
                text = title
                Expressive.text(this, Expressive.labelLarge, M3.onSurface)
            })
            addView(TextView(this@WhitelistCleanupActivity).apply {
                text = desc
                Expressive.text(this, Expressive.labelMedium, M3.hint)
            })
            addView(EditText(this@WhitelistCleanupActivity).apply {
                setText(pref.value)
                setTextColor(M3.onSurface)
                setHintTextColor(M3.hint)
                textSize = 13f
                isSingleLine = true
                inputType = InputType.TYPE_CLASS_TEXT
                doAfterTextChanged {
                    pref.value = it?.toString() ?: ""
                    WhitelistCleanupConfig.arm()
                    refreshStatus()
                }
            }, LinearLayout.LayoutParams(FILL, WRAP).apply { topMargin = 6.dp })
        }

    private fun gap(size: Int = 8.dp) = LinearLayout.LayoutParams(FILL, WRAP).apply { topMargin = size }
}
