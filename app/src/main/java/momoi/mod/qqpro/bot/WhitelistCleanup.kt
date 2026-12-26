package momoi.mod.qqpro.bot

import android.content.Context
import com.tencent.qqnt.kernel.api.IMsgService
import com.tencent.qqnt.kernel.api.IRecentContactService
import com.tencent.qqnt.kernel.api.IKernelService
import com.tencent.qqnt.kernel.nativeinterface.CompleteRecentContactInfo
import com.tencent.qqnt.kernel.nativeinterface.Contact
import com.tencent.qqnt.kernel.nativeinterface.IClearMsgRecordsCallback
import com.tencent.qqnt.kernel.nativeinterface.IKernelRecentSnapShotCallback
import com.tencent.qqnt.kernel.nativeinterface.IMsgOperateCallback
import com.tencent.qqnt.kernel.nativeinterface.IOperateHiddenSessionCallback
import com.tencent.qqnt.kernel.nativeinterface.MsgRecord
import com.tencent.qqnt.kernel.nativeinterface.PicElement
import com.tencent.qqnt.kernel.nativeinterface.RecentContactInfo
import momoi.mod.qqpro.enums.ChatType
import momoi.mod.qqpro.lib.safeCacheDir
import momoi.mod.qqpro.msg.getImageUrl
import momoi.mod.qqpro.util.Utils
import momoi.mod.qqpro.util.runOnUi
import mqq.app.MobileQQ
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 白名单清理引擎：只保留白名单内的用户/群聊的消息与图片，其余在第 3 次启动时清除。
 *
 * 清理分三层，且严格按会话归属：
 *  1. QQ 内核聊天记录：[IMsgService.clearMsgRecords] 逐个清空非白名单会话（等价于 QQ 原生「清空聊天记录」）。
 *  2. 图片：清空前从该会话最近 [IMAGE_SCAN_LIMIT] 条内核消息的 [PicElement] 收集 sourcePath / thumbPath /
 *     md5 / url，再从 Bot 会话上下文与 DSH 桥接流水收集 pics 引用；只删除位于本应用私有目录内、
 *     且未被任何白名单会话引用的图片文件与缓存（qqmax_bot_img、safeCacheDir 的 md5 缓存）。
 *  3. QQ Max 自己的持久化数据：BotSessionStore / BotMemoryStore / BotBridgeStore 中该会话的记录。
 *
 * 入口 [onLaunch] 挂在 [momoi.mod.qqpro.hook.BotBootstrap]（MsfService.onCreate），
 * 因此即使 AI 机器人总开关关闭也会照常执行；倒计时与名单存于 SharedPreferences，重启不丢失。
 */
object WhitelistCleanup {

    private const val IMAGE_SCAN_LIMIT = 200
    private const val KERNEL_WAIT_ROUNDS = 45
    private const val KERNEL_WAIT_MS = 2_000L
    private const val CLEAR_TIMEOUT_SEC = 6L
    private const val SCAN_TIMEOUT_SEC = 4L

    private data class Target(
        val chatType: Int,
        val peerUid: String,
        val peerUin: Long,
        val title: String,
    ) {
        val isGroup: Boolean get() = chatType == ChatType.GROUP
        val sessionKey: String get() = (if (isGroup) "g:" else "p:") + peerUid
    }

    /** 受保护的白名单图片引用集合（防止同一张图在白名单会话里也被用到时被误删）。 */
    private class Guard(
        val roots: List<String>,
        val paths: Set<String>,
        val md5s: Set<String>,
        val urlCaches: Set<String>,
    )

    /** QQ 进程启动时调用一次（MsfService.onCreate）。 */
    fun onLaunch(context: Context) {
        if (!WhitelistCleanupConfig.enabled.value || !WhitelistCleanupConfig.pending.value) return
        val left = WhitelistCleanupConfig.launchesLeft.value - 1
        if (left > 0) {
            WhitelistCleanupConfig.launchesLeft.value = left
            Utils.log("whitelist-cleanup: launch tick, left=$left")
            return
        }
        // 第 3 次启动：先消费掉倒计时，避免清理途中进程被杀导致重复执行；失败再恢复。
        WhitelistCleanupConfig.pending.value = false
        WhitelistCleanupConfig.launchesLeft.value = WhitelistCleanupConfig.LAUNCHES
        Thread {
            val ok = runCatching { runCleanup(context.applicationContext) }
                .onFailure { Utils.log("whitelist-cleanup: failed: $it") }
                .getOrDefault(false)
            if (!ok) {
                WhitelistCleanupConfig.pending.value = true
                WhitelistCleanupConfig.launchesLeft.value = 1
                WhitelistCleanupConfig.lastResult.value = "内核未就绪，清理顺延到下次启动重试"
                Utils.log("whitelist-cleanup: deferred to next launch")
            }
        }.apply {
            isDaemon = true
            name = "whitelist-cleanup"
        }.start()
    }

    /** 供设置页「立即清理」调用；同步执行并返回结果摘要。 */
    fun runNow(context: Context): String {
        val ok = runCatching { runCleanup(context.applicationContext) }
            .onFailure { Utils.log("whitelist-cleanup: manual failed: $it") }
            .getOrDefault(false)
        return if (ok) {
            WhitelistCleanupConfig.lastResult.value
        } else {
            WhitelistCleanupConfig.lastResult.value = "内核未就绪，请稍后重试"
            "内核未就绪，请稍后重试"
        }
    }

    // ── core ────────────────────────────────────────────────────────────────────

    private fun runCleanup(app: Context): Boolean {
        val kernel = waitForKernelService()
            ?: run { Utils.log("whitelist-cleanup: kernel not ready"); return false }
        val msgs = runCatching { kernel.msgService }.getOrNull()
        val recents = runCatching { kernel.recentContactService }.getOrNull()
        Utils.log("whitelist-cleanup: kernel ready msg=${msgs != null} recent=${recents != null}")
        if (msgs == null || recents == null) return false

        val targets = collectTargets(recents, msgs)
        Utils.log("whitelist-cleanup: discovered ${targets.size} conversation(s)")
        val includeImages = WhitelistCleanupConfig.includeImages.value

        // 先算出白名单会话引用的图片，作为保护集。
        val protectedRefs = LinkedHashSet<String>()
        if (includeImages) {
            targets.forEach { t ->
                if (isAllowed(t)) protectedRefs.addAll(collectRefs(msgs, t, app))
            }
        }
        val roots = allowedRoots(app)
        val guard = Guard(
            roots = roots,
            paths = refsToPaths(protectedRefs, app),
            md5s = refsToMd5s(protectedRefs),
            urlCaches = refsToUrlCaches(protectedRefs),
        )

        var clearedChats = 0
        var failedChats = 0
        var deletedPics = 0
        targets.forEach { t ->
            if (isAllowed(t)) return@forEach
            if (includeImages) {
                deletedPics += deleteRefs(collectRefs(msgs, t, app), guard, app)
            }
            val ok = clearKernelRecords(msgs, t)
            // Bot 侧会话/记忆/桥接流水一并清理
            runCatching { BotSessionStore.clearKey(t.sessionKey) }
            runCatching { BotMemoryStore.clearKey(t.sessionKey) }
            if (ok) clearedChats++ else failedChats++
        }
        // 桥接消息流水按会话再兜底过滤一次（覆盖已不在最近会话里的历史流水）
        runCatching {
            BotBridgeStore.clearExcept { type, peer, uid ->
                WhitelistCleanupConfig.isAllowed(type == "group", peer.toLongOrNull() ?: 0L, uid) ||
                    WhitelistCleanupConfig.isAllowed(type == "group", uid.toLongOrNull() ?: 0L, peer)
            }
        }

        val result = buildString {
            append("已清理 $clearedChats 个会话")
            if (includeImages) append(" · 删除 $deletedPics 张图片")
            if (failedChats > 0) append(" · $failedChats 个清空失败")
        }
        WhitelistCleanupConfig.lastResult.value = result
        Utils.log("whitelist-cleanup: $result")
        runOnUi { Utils.toast(app, "白名单清理完成：$result", longDuration = true) }
        return true
    }

    private fun isAllowed(t: Target): Boolean =
        WhitelistCleanupConfig.isAllowed(t.isGroup, t.peerUin, t.peerUid)

    private fun waitForKernelService(): IKernelService? {
        repeat(KERNEL_WAIT_ROUNDS) {
            val app = runCatching { MobileQQ.sMobileQQ.peekAppRuntime() }.getOrNull()
            val ks = runCatching {
                app?.getRuntimeService(IKernelService::class.java, "")
            }.getOrNull() as? IKernelService
            if (ks != null && KernelBridge.ready() &&
                runCatching { ks.msgService }.getOrNull() != null &&
                runCatching { ks.recentContactService }.getOrNull() != null
            ) return ks
            try {
                Thread.sleep(KERNEL_WAIT_MS)
            } catch (_: InterruptedException) {
                return null
            }
        }
        return null
    }

    /** 枚举全部需要检查的会话：内核最近会话快照 + 隐藏会话 + Bot 持久化过的会话。 */
    private fun collectTargets(recents: IRecentContactService, msgs: IMsgService): List<Target> {
        val byKey = LinkedHashMap<String, Target>()
        fun add(chatType: Int, peerUid: String, peerUin: Long, title: String) {
            if (peerUid.isBlank() && peerUin == 0L) return
            if (chatType != ChatType.PRIVATE && chatType != ChatType.GROUP) return
            val uid = peerUid.ifBlank { peerUin.toString() }
            val key = "$chatType|$uid"
            val known = byKey[key]
            if (known == null || (known.peerUin == 0L && peerUin != 0L)) {
                val uin = if (peerUin != 0L) peerUin else resolveUin(chatType, uid)
                byKey[key] = Target(chatType, uid, uin, title)
            }
        }

        runCatching {
            recents.a()?.forEach { info: RecentContactInfo ->
                add(info.chatType, info.peerUid.orEmpty(), info.peerUin, info.peerName.orEmpty())
            }
        }.onFailure { Utils.log("whitelist-cleanup: recent snapshot failed: $it") }

        // 内存快照为空时尝试异步拉取一次完整快照。
        if (byKey.isEmpty()) {
            val latch = CountDownLatch(1)
            val holder = ArrayList<RecentContactInfo>()
            runCatching {
                recents.getRecentContactListSnapShot(1_000, object : IKernelRecentSnapShotCallback {
                    override fun onResult(code: Int, msg: String?, info: CompleteRecentContactInfo?) {
                        if (code == 0) info?.changedList?.let { synchronized(holder) { holder.addAll(it) } }
                        latch.countDown()
                    }
                })
            }.onFailure { latch.countDown() }
            runCatching { latch.await(SCAN_TIMEOUT_SEC, TimeUnit.SECONDS) }
            synchronized(holder) {
                holder.forEach { info ->
                    add(info.chatType, info.peerUid.orEmpty(), info.peerUin, info.peerName.orEmpty())
                }
            }
        }

        // 群助手 / 屏蔽的会话不在最近会话列表里，单独枚举一次，避免漏清。
        runCatching {
            val latch = CountDownLatch(1)
            val holder = ArrayList<com.tencent.qqnt.kernel.nativeinterface.RecentHiddenSesionInfo>()
            msgs.getRecentHiddenSesionList(object : IOperateHiddenSessionCallback {
                override fun onResult(
                    code: Int,
                    msg: String?,
                    list: ArrayList<com.tencent.qqnt.kernel.nativeinterface.RecentHiddenSesionInfo>?,
                ) {
                    if (code == 0 && list != null) synchronized(holder) { holder.addAll(list) }
                    latch.countDown()
                }
            })
            runCatching { latch.await(SCAN_TIMEOUT_SEC, TimeUnit.SECONDS) }
            synchronized(holder) {
                holder.forEach { info ->
                    add(info.chatType, info.peerUid.orEmpty(), info.peerUin?.toLongOrNull() ?: 0L, "")
                }
            }
        }.onFailure { Utils.log("whitelist-cleanup: hidden sessions failed: $it") }

        BotSessionStore.allKeys().forEach { key ->
            when {
                key.startsWith("g:") -> add(ChatType.GROUP, key.removePrefix("g:"), 0L, "")
                key.startsWith("p:") -> add(ChatType.PRIVATE, key.removePrefix("p:"), 0L, "")
            }
        }
        return byKey.values.toList()
    }

    private fun resolveUin(chatType: Int, peerUid: String): Long {
        if (peerUid.isBlank()) return 0L
        if (chatType == ChatType.GROUP) return peerUid.toLongOrNull() ?: 0L
        return KernelBridge.uinOf(peerUid)
    }

    private fun clearKernelRecords(msgs: IMsgService, t: Target): Boolean {
        if (t.peerUid.isBlank()) return false
        val latch = CountDownLatch(1)
        var code = -1
        var msg = ""
        runCatching {
            msgs.clearMsgRecords(Contact(t.chatType, t.peerUid, ""), IClearMsgRecordsCallback { c, m, _ ->
                code = c
                msg = m.orEmpty()
                latch.countDown()
            })
        }.onFailure {
            Utils.log("whitelist-cleanup: clearMsgRecords threw: $it")
            latch.countDown()
        }
        val done = runCatching { latch.await(CLEAR_TIMEOUT_SEC, TimeUnit.SECONDS) }.getOrDefault(false)
        if (!done || code != 0) {
            Utils.log("whitelist-cleanup: clear ${t.sessionKey} failed done=$done code=$code msg=$msg")
            return false
        }
        return true
    }

    // ── image references ────────────────────────────────────────────────────────

    /** 收集一个会话关联的全部图片引用：内核消息 PicElement + Bot 上下文 + DSH 桥接流水。 */
    private fun collectRefs(msgs: IMsgService, t: Target, app: Context): Set<String> {
        val out = LinkedHashSet<String>()
        if (t.peerUid.isNotBlank()) {
            val latch = CountDownLatch(1)
            val holder = ArrayList<MsgRecord>()
            runCatching {
                msgs.getLatestDbMsgs(Contact(t.chatType, t.peerUid, ""), IMAGE_SCAN_LIMIT,
                    object : IMsgOperateCallback {
                        override fun onResult(code: Int, msg: String?, records: ArrayList<MsgRecord>?) {
                            if (code == 0 && records != null) synchronized(holder) { holder.addAll(records) }
                            latch.countDown()
                        }
                    })
            }.onFailure { latch.countDown() }
            runCatching { latch.await(SCAN_TIMEOUT_SEC, TimeUnit.SECONDS) }
            synchronized(holder) {
                holder.forEach { r: MsgRecord ->
                    r.elements?.forEach { e ->
                        e.picElement?.let { p -> out.addAll(picRefs(p)) }
                    }
                }
            }
        }
        out.addAll(BotSessionStore.picsOf(t.sessionKey))
        out.addAll(BotBridgeStore.picsFor(
            type = if (t.isGroup) "group" else "private",
            peer = t.peerUin.toString(),
            peerUid = t.peerUid,
        ))
        // BotImage 缓存的 url: 引用同样按会话收集，避免只删 path: 留下缩略缓存。
        return out
    }

    private fun picRefs(p: PicElement): List<String> {
        val out = ArrayList<String>()
        p.sourcePath?.takeIf { it.isNotBlank() }?.let { out += "path:$it" }
        p.thumbPath?.values?.forEach { v ->
            if (!v.isNullOrBlank()) out += "path:$v"
        }
        p.md5HexStr?.takeIf { it.isNotBlank() }?.let { out += "md5:$it" }
        p.originImageMd5?.takeIf { it.isNotBlank() }?.let { out += "md5:$it" }
        runCatching { p.getImageUrl() }.getOrNull()?.takeIf { it.isNotBlank() }?.let { out += "url:$it" }
        return out
    }

    private fun allowedRoots(app: Context): List<String> {
        val dirs = listOfNotNull(
            app.filesDir,
            app.cacheDir,
            app.externalCacheDir,
            runCatching { app.getExternalFilesDir(null) }.getOrNull(),
        )
        return dirs.mapNotNull { runCatching { it.canonicalPath }.getOrNull() }
    }

    private fun isUnder(path: String, roots: List<String>): Boolean =
        roots.any { root -> path == root || path.startsWith(root + File.separator) }

    private fun refsToPaths(refs: Set<String>, app: Context): Set<String> {
        val out = LinkedHashSet<String>()
        refs.forEach { ref ->
            if (!ref.startsWith("path:")) return@forEach
            runCatching {
                val canonical = File(ref.removePrefix("path:")).canonicalPath
                if (isUnder(canonical, allowedRoots(app))) out += canonical
            }
        }
        return out
    }

    private fun refsToMd5s(refs: Set<String>): Set<String> =
        refs.filter { it.startsWith("md5:") }.map { it.removePrefix("md5:").lowercase() }.toSet()

    private fun refsToUrlCaches(refs: Set<String>): Set<String> =
        refs.filter { it.startsWith("url:") }
            .map { "u_" + Integer.toHexString(it.removePrefix("url:").hashCode()) + ".img" }
            .toSet()

    /** 删除非白名单会话引用的本地图片与缓存，返回成功删除的文件数。 */
    private fun deleteRefs(refs: Set<String>, guard: Guard, app: Context): Int {
        var deleted = 0
        val urlCacheDir = File(app.cacheDir, "qqmax_bot_img")
        val cacheDir = app.safeCacheDir

        refs.forEach { ref ->
            when {
                ref.startsWith("path:") -> {
                    runCatching {
                        val f = File(ref.removePrefix("path:"))
                        if (!f.isFile) return@runCatching
                        val canonical = f.canonicalPath
                        if (!isUnder(canonical, guard.roots)) return@runCatching
                        if (guard.paths.contains(canonical)) return@runCatching
                        if (f.delete()) deleted++
                    }
                }
                ref.startsWith("url:") -> {
                    val name = "u_" + Integer.toHexString(ref.removePrefix("url:").hashCode()) + ".img"
                    if (guard.urlCaches.contains(name)) return@forEach
                    val f = File(urlCacheDir, name)
                    if (f.isFile && runCatching { f.delete() }.getOrDefault(false)) deleted++
                }
                ref.startsWith("md5:") -> {
                    val md5 = ref.removePrefix("md5:").lowercase()
                    if (guard.md5s.contains(md5)) return@forEach
                    if (cacheDir == null || md5.isBlank()) return@forEach
                    val safe = md5.filter { it in 'a'..'f' || it in '0'..'9' }
                    if (safe.length != md5.length) return@forEach // 防路径穿越
                    for (ext in arrayOf("jpg", "png", "gif", "webp", "img")) {
                        val f = File(cacheDir, "$safe.$ext")
                        if (f.isFile && runCatching { f.delete() }.getOrDefault(false)) deleted++
                    }
                }
            }
        }
        return deleted
    }
}
