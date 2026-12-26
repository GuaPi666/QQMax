package momoi.mod.qqpro.bot

import momoi.mod.qqpro.BooleanPref
import momoi.mod.qqpro.IntPref
import momoi.mod.qqpro.Pref
import momoi.mod.qqpro.StringPref

/**
 * 白名单清理（第三次启动生效）的配置。
 *
 * 与 [BotConfig.allowGroups] / [BotConfig.allowUsers] 刻意分开：机器人白名单是「机器人放行名单，
 * 空名单=全部放行」，而本功能是「只保留名单内的会话，空名单=全部清除」，语义相反，不能共用。
 *
 * 倒计时语义：开启功能或修改白名单后调用 [arm]，把 [launchesLeft] 重置为 [LAUNCHES]（3）。
 * 此后每次 QQ 进程启动递减 1，第 3 次启动减到 0 时执行清理，并把 [pending] 置回 false。
 * 所以「接下来的第三次启动软件时自动清除」= 启用后重新打开软件两次不清，第三次打开时清除。
 */
object WhitelistCleanupConfig {

    /** 默认等待的启动次数。 */
    const val LAUNCHES = 3

    /** 总开关，默认关闭，避免在用户尚未配置白名单时误删。 */
    val enabled = BooleanPref("wlclean_enabled", false)

    /** 保留的好友 QQ 号（逗号分隔）。私聊会话的对方 QQ 号命中即保留。 */
    val allowUsers = StringPref("wlclean_allow_users", "")

    /** 保留的群号（逗号分隔）。群聊会话的群号命中即保留。 */
    val allowGroups = StringPref("wlclean_allow_groups", "")

    /** 是否同时删除白名单外会话的图片（内核 PicElement 本地文件 + QQ Max 图片缓存）。 */
    val includeImages = BooleanPref("wlclean_include_images", true)

    /** 是否处于「等待第 3 次启动」的倒计时中。清理完成后自动置 false。 */
    val pending = BooleanPref("wlclean_pending", false)

    /** 距离执行清理还剩几次启动（1..3）。 */
    val launchesLeft = IntPref("wlclean_launches_left", LAUNCHES)

    /** 最近一次清理的结果摘要，供设置页显示。 */
    val lastResult = StringPref("wlclean_last_result", "")

    /** 全部设置项，纳入 [momoi.mod.qqpro.Settings.all] 的导出/导入。 */
    val all: List<Pref<*>> = listOf(
        enabled, allowUsers, allowGroups, includeImages, pending, launchesLeft, lastResult,
    )

    /** 开始（或重新开始）3 次启动倒计时。 */
    fun arm() {
        pending.value = true
        launchesLeft.value = LAUNCHES
    }

    /** 取消待执行的清理。 */
    fun disarm() {
        pending.value = false
        launchesLeft.value = LAUNCHES
    }

    /** 把某个 QQ 号 / 群号加入或移出保留名单，返回是否发生变化。 */
    fun setId(pref: StringPref, id: Long, on: Boolean): Boolean {
        if (id == 0L) return false
        val cur = BotConfig.ids(pref.value).toMutableSet()
        val changed = if (on) cur.add(id) else cur.remove(id)
        if (changed) pref.value = cur.sorted().joinToString(",")
        return changed
    }

    /**
     * 该会话是否在保留名单内。
     *
     * 私聊按对方 QQ 号、群聊按群号匹配；peerUid 兜底（群聊 peerUid 通常就是群号字符串，
     * 少部分内核版本私聊 uid 也可能是纯数字），因此两者任一命中即视为保留。
     * 白名单为空时返回 false（即全部清除），与「只保留白名单中的」一致。
     */
    fun isAllowed(isGroup: Boolean, peerUin: Long, peerUid: String = ""): Boolean {
        val ids = BotConfig.ids(if (isGroup) allowGroups.value else allowUsers.value)
        if (ids.isEmpty()) return false
        if (peerUin != 0L && ids.contains(peerUin)) return true
        val uidNum = peerUid.toLongOrNull() ?: return false
        return uidNum != 0L && ids.contains(uidNum)
    }

    /** 设置页上的一行状态说明。 */
    fun statusText(): String {
        if (!enabled.value) return "未启用（不会自动清理）"
        if (!pending.value) return "已启用 · 等待重新指定清理计划"
        val left = launchesLeft.value.coerceIn(1, LAUNCHES)
        return "已启用 · 还剩 $left 次启动后自动清除"
    }
}
