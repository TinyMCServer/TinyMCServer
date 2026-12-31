package dev.tinymcserver.app.core.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.Build
import android.view.View
import android.widget.RemoteViews
import dev.tinymcserver.app.MainActivity
import dev.tinymcserver.app.R
import dev.tinymcserver.app.core.i18n.t
import dev.tinymcserver.app.core.model.InstanceState
import dev.tinymcserver.app.core.model.ServerInstance
import dev.tinymcserver.app.core.server.ServerManager
import dev.tinymcserver.app.core.storage.InstanceStore
import dev.tinymcserver.app.core.storage.StorageUsage
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

/**
 * 桌面小组件（单实例卡片）的渲染与刷新。
 *
 * 两种布局随尺寸自动切换：
 *  - 2×2（152×152dp）：顶栏 + 大内存环 + 一行玩家/时长
 *  - 4×2（320×152dp）：顶栏 + 内存/玩家两个环 + 已运行/磁盘两行 + 圆形启停按钮
 *
 * 每个小组件在 SharedPreferences 里记住绑定的实例 id；状态变化由 [ServerService] 的看护循环、
 * [AppViewModel.refresh]、[WidgetActionReceiver] 主动推送刷新。
 */
object WidgetUpdater {

    private const val PREFS = "tinymc_widgets"
    private const val KEY_PREFIX = "instance_"
    /** 宽度分档：2×2 约 152dp，3×2 约 232dp，4×2 约 320dp */
    private const val MEDIUM_MIN_WIDTH_DP = 195
    private const val WIDE_MIN_WIDTH_DP = 275

    /** 点击卡片打开控制台时传给 MainActivity 的 extra */
    const val EXTRA_OPEN_INSTANCE = "open_instance"
    /** 广播动作里携带的小组件 id */
    const val EXTRA_WIDGET_ID = "widget_id"

    const val ACTION_START = "dev.tinymcserver.app.widget.ACTION_START"
    const val ACTION_STOP = "dev.tinymcserver.app.widget.ACTION_STOP"
    const val ACTION_REFRESH = "dev.tinymcserver.app.widget.ACTION_REFRESH"

    private data class DiskCache(val bytes: Long, val at: Long)
    private val diskCache = ConcurrentHashMap<String, DiskCache>()
    private val diskScanning = ConcurrentHashMap.newKeySet<String>()

    fun boundInstanceId(ctx: Context, widgetId: Int): String? =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_PREFIX + widgetId, null)

    fun setBoundInstance(ctx: Context, widgetId: Int, instanceId: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_PREFIX + widgetId, instanceId).apply()
    }

    fun clearBinding(ctx: Context, widgetId: Int) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(KEY_PREFIX + widgetId).apply()
    }

    /** 系统恢复备份后小组件 id 会变，把原绑定迁移到新 id */
    fun remapBindings(ctx: Context, oldIds: IntArray, newIds: IntArray) {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val edit = prefs.edit()
        val n = minOf(oldIds.size, newIds.size)
        for (i in 0 until n) {
            val old = prefs.getString(KEY_PREFIX + oldIds[i], null) ?: continue
            edit.putString(KEY_PREFIX + newIds[i], old)
        }
        edit.apply()
    }

    /** 刷新所有已添加的小组件（没有小组件时直接返回） */
    fun updateAll(ctx: Context) {
        val app = ctx.applicationContext
        val mgr = AppWidgetManager.getInstance(app) ?: return
        val ids = mgr.getAppWidgetIds(ComponentName(app, ServerWidgetProvider::class.java))
        if (ids == null || ids.isEmpty()) return
        update(app, mgr, ids)
    }

    fun updateOne(ctx: Context, widgetId: Int) {
        if (widgetId == AppWidgetManager.INVALID_APPWIDGET_ID) return
        val app = ctx.applicationContext
        val mgr = AppWidgetManager.getInstance(app) ?: return
        update(app, mgr, intArrayOf(widgetId))
    }

    private fun update(app: Context, mgr: AppWidgetManager, ids: IntArray) {
        val instances = runCatching { InstanceStore.load(app) }.getOrDefault(mutableListOf())
        for (id in ids) {
            val views = runCatching {
                when (sizeMode(app, mgr, id)) {
                    SizeMode.WIDE -> buildWide(app, id, instances)
                    SizeMode.MEDIUM -> buildMedium(app, id, instances)
                    SizeMode.SMALL -> buildSmall(app, id, instances)
                }
            }.getOrNull() ?: continue
            runCatching { mgr.updateAppWidget(id, views) }
        }
    }

    private enum class SizeMode { SMALL, MEDIUM, WIDE }

    /**
     * 按桌面上报的宽度给小组件分档。
     *
     * OPTION_APPWIDGET_MIN_WIDTH 是竖屏（窄方向）宽度、MAX_WIDTH 是横屏（宽方向）宽度，
     * 各桌面报得并不统一；取两者中较小的那个作为分档依据，避免横屏值把 3 列抬进 4×2 档。
     * 2×2 约 152dp、3×2 约 232dp、4×2 约 320dp。
     */
    private fun sizeMode(ctx: Context, mgr: AppWidgetManager, widgetId: Int): SizeMode {
        val opt = runCatching { mgr.getAppWidgetOptions(widgetId) }.getOrNull() ?: return SizeMode.SMALL
        val minW = opt.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0)
        val maxW = opt.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 0)
        val w = listOf(minW, maxW).filter { it > 0 }.minOrNull() ?: return SizeMode.SMALL
        // 平板（sw ≥ 600dp）没有中卡：3 列及以上一律用宽卡，只有 2 列用小卡；中卡专属手机 3×2
        val isTablet = ctx.resources.configuration.smallestScreenWidthDp >= 600
        return when {
            w >= WIDE_MIN_WIDTH_DP -> SizeMode.WIDE
            w >= MEDIUM_MIN_WIDTH_DP -> if (isTablet) SizeMode.WIDE else SizeMode.MEDIUM
            else -> SizeMode.SMALL
        }
    }

    // ---------------- 公共数据 ----------------

    private data class Snapshot(
        val inst: ServerInstance?,
        val instId: String?,
        val state: InstanceState,
        val stateText: String,
        val players: Int,
        val maxPlayers: Int,
        val memUsedMb: Long,
        val memMaxMb: Long,
        val uptimeMs: Long,
        val diskText: String,
    )

    private fun snapshot(app: Context, instId: String?, instances: List<ServerInstance>): Snapshot {
        val inst = instId?.let { id -> instances.firstOrNull { it.id == id } }
        if (inst == null) {
            return Snapshot(null, instId, InstanceState.STOPPED, "-", 0, 0, 0, 0, 0, "-")
        }
        val cfg = inst.config
        val st = ServerManager.controllerOrNull(inst.id)?.state?.value
        val state = st?.state ?: InstanceState.STOPPED
        val running = state == InstanceState.RUNNING
        val maxP = if (st != null && st.maxPlayers > 0) st.maxPlayers else cfg.maxPlayers
        val maxMem = if (st != null && st.memoryMaxMb > 0) st.memoryMaxMb else cfg.xmxMb.toLong()
        val used = if (running && st != null) st.memoryUsedMb else 0L
        val players = if (running && st != null) st.players else 0
        val uptime = if (running && st != null && st.startedAt > 0) System.currentTimeMillis() - st.startedAt else 0L
        return Snapshot(
            inst, instId, state, stateTextOf(state),
            players, maxP,
            if (running) used else 0L, maxMem,
            uptime,
            diskText(app, inst.id),
        )
    }

    private fun stateTextOf(s: InstanceState): String = when (s) {
        InstanceState.RUNNING -> t("运行中")
        InstanceState.STARTING -> t("启动中")
        InstanceState.STOPPING -> t("停止中")
        InstanceState.CRASHED -> t("已崩溃")
        InstanceState.STOPPED -> t("已停止")
    }

    private fun openConsoleIntent(ctx: Context, widgetId: Int, inst: ServerInstance?): PendingIntent {
        val open = Intent(ctx, MainActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
            if (inst != null) putExtra(EXTRA_OPEN_INSTANCE, inst.id)
        }
        return PendingIntent.getActivity(
            ctx, widgetId, open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun ringColorForMemory(ctx: Context, frac: Float): Int = ctx.getColor(
        when {
            frac >= 0.95f -> R.color.widget_ring_red
            frac >= 0.80f -> R.color.widget_ring_amber
            else -> R.color.widget_ring_mem
        }
    )

    private fun dotColor(ctx: Context, state: InstanceState): Int = ctx.getColor(
        when (state) {
            InstanceState.RUNNING -> R.color.widget_ring_mem
            InstanceState.STARTING, InstanceState.STOPPING -> R.color.widget_ring_amber
            InstanceState.CRASHED -> R.color.widget_ring_red
            InstanceState.STOPPED -> R.color.widget_sub
        }
    )

    private fun stateCapRes(state: InstanceState): Int = when (state) {
        InstanceState.RUNNING -> R.drawable.widget_cap_green
        InstanceState.STARTING, InstanceState.STOPPING -> R.drawable.widget_cap_amber
        InstanceState.CRASHED -> R.drawable.widget_cap_red
        InstanceState.STOPPED -> R.drawable.widget_cap_gray
    }

    // ---------------- 两种布局 ----------------

    /** 2×2 小卡：顶栏 + 大内存环 + 一行玩家/时长，无按钮 */
    private fun buildSmall(app: Context, widgetId: Int, instances: List<ServerInstance>): RemoteViews {
        val views = RemoteViews(app.packageName, R.layout.widget_small)
        val instId = boundInstanceId(app, widgetId)
        val s = snapshot(app, instId, instances)
        views.setOnClickPendingIntent(R.id.widget_root, openConsoleIntent(app, widgetId, s.inst))

        views.setTextViewText(R.id.widget_dot, "●")
        views.setTextColor(R.id.widget_dot, dotColor(app, s.state))
        views.setTextViewText(R.id.widget_name, s.inst?.config?.name ?: t("实例已删除"))

        val memFrac = if (s.memMaxMb > 0) (s.memUsedMb.toFloat() / s.memMaxMb) else 0f
        val running = s.state == InstanceState.RUNNING
        views.setImageViewBitmap(
            R.id.widget_ring_bg,
            ringBitmap(app, if (running) memFrac else 0f, ringColorForMemory(app, memFrac), 78, 7)
        )
        views.setTextViewText(R.id.widget_ring_value, if (running) "${(memFrac * 100).roundToInt()}%" else "–")
        views.setTextViewText(R.id.widget_ring_label, t("内存"))

        val bottom = when {
            s.inst == null -> t("点击卡片打开应用")
            running -> t("玩家 %s/%s · 已运行 %s", s.players, s.maxPlayers, formatUptime(s.uptimeMs))
            else -> "${s.stateText} · ${t("点击卡片进入控制台")}"
        }
        views.setTextViewText(R.id.widget_bottom_line, bottom)
        return views
    }

    /** 3×2 中卡：大号玩家 / 内存数字 + 底部一行时长·磁盘 + 小启停按钮 */
    private fun buildMedium(app: Context, widgetId: Int, instances: List<ServerInstance>): RemoteViews {
        val views = RemoteViews(app.packageName, R.layout.widget_medium)
        val instId = boundInstanceId(app, widgetId)
        val s = snapshot(app, instId, instances)
        val running = s.state == InstanceState.RUNNING
        views.setOnClickPendingIntent(R.id.widget_root, openConsoleIntent(app, widgetId, s.inst))

        views.setTextViewText(R.id.widget_dot, "●")
        views.setTextColor(R.id.widget_dot, dotColor(app, s.state))
        views.setTextViewText(R.id.widget_name, s.inst?.config?.name ?: t("实例已删除"))

        // 状态胶囊
        if (s.inst == null) {
            views.setViewVisibility(R.id.widget_state_pill, View.GONE)
        } else {
            views.setViewVisibility(R.id.widget_state_pill, View.VISIBLE)
            views.setTextViewText(R.id.widget_state_pill, s.stateText)
            views.setInt(R.id.widget_state_pill, "setBackgroundResource", stateCapRes(s.state))
        }

        // 大号数字：玩家 / 内存
        views.setTextViewText(R.id.widget_players_value, if (running) "${s.players}/${s.maxPlayers}" else "–")
        views.setTextViewText(R.id.widget_players_label, t("玩家"))
        val memFrac = if (s.memMaxMb > 0) (s.memUsedMb.toFloat() / s.memMaxMb) else 0f
        views.setTextViewText(R.id.widget_mem_value, if (running) "${(memFrac * 100).roundToInt()}%" else "–")
        views.setTextColor(
            R.id.widget_mem_value,
            if (running && memFrac >= 0.95f) app.getColor(R.color.widget_ring_red)
            else app.getColor(R.color.widget_text)
        )
        views.setTextViewText(R.id.widget_mem_label, t("内存"))

        // 底部一行：已运行 · 磁盘
        val bottom = when {
            s.inst == null -> t("点击卡片打开应用")
            running -> t("已运行") + " " + formatUptime(s.uptimeMs) + " · " + s.diskText
            else -> s.stateText + " · " + t("点击卡片进入控制台")
        }
        views.setTextViewText(R.id.widget_bottom_line, bottom)

        // 小启停按钮
        when {
            s.inst == null || s.state == InstanceState.STARTING || s.state == InstanceState.STOPPING -> {
                views.setViewVisibility(R.id.widget_action, View.GONE)
            }
            running -> {
                views.setViewVisibility(R.id.widget_action, View.VISIBLE)
                views.setInt(R.id.widget_action, "setBackgroundResource", R.drawable.widget_btn_stop)
                views.setImageViewResource(R.id.widget_action, R.drawable.ic_widget_stop)
                views.setOnClickPendingIntent(R.id.widget_action, actionIntent(app, widgetId, ACTION_STOP))
            }
            else -> { // STOPPED / CRASHED
                views.setViewVisibility(R.id.widget_action, View.VISIBLE)
                views.setInt(R.id.widget_action, "setBackgroundResource", R.drawable.widget_btn)
                views.setImageViewResource(R.id.widget_action, R.drawable.ic_widget_play)
                views.setOnClickPendingIntent(R.id.widget_action, actionIntent(app, widgetId, ACTION_START))
            }
        }
        return views
    }

    /** 4×2 宽卡：两个环 + 已运行/磁盘 + 圆形按钮 */
    private fun buildWide(app: Context, widgetId: Int, instances: List<ServerInstance>): RemoteViews {
        val views = RemoteViews(app.packageName, R.layout.widget_wide)
        val instId = boundInstanceId(app, widgetId)
        val s = snapshot(app, instId, instances)
        val running = s.state == InstanceState.RUNNING
        views.setOnClickPendingIntent(R.id.widget_root, openConsoleIntent(app, widgetId, s.inst))

        views.setTextViewText(R.id.widget_dot, "●")
        views.setTextColor(R.id.widget_dot, dotColor(app, s.state))
        views.setTextViewText(R.id.widget_name, s.inst?.config?.name ?: t("实例已删除"))

        // 状态胶囊
        if (s.inst == null) {
            views.setViewVisibility(R.id.widget_state_pill, View.GONE)
        } else {
            views.setViewVisibility(R.id.widget_state_pill, View.VISIBLE)
            views.setTextViewText(R.id.widget_state_pill, s.stateText)
            views.setInt(R.id.widget_state_pill, "setBackgroundResource", stateCapRes(s.state))
        }

        // 内存环
        val memFrac = if (s.memMaxMb > 0) (s.memUsedMb.toFloat() / s.memMaxMb) else 0f
        views.setImageViewBitmap(
            R.id.widget_ring_mem_bg,
            ringBitmap(app, if (running) memFrac else 0f, ringColorForMemory(app, memFrac), 58, 6)
        )
        views.setTextViewText(R.id.widget_ring_mem_value, if (running) "${(memFrac * 100).roundToInt()}%" else "–")
        views.setTextViewText(R.id.widget_ring_mem_label, t("内存"))

        // 玩家环
        val plyFrac = if (s.maxPlayers > 0) (s.players.toFloat() / s.maxPlayers) else 0f
        views.setImageViewBitmap(
            R.id.widget_ring_players_bg,
            ringBitmap(app, if (running) plyFrac else 0f, app.getColor(R.color.widget_ring_players), 58, 6)
        )
        views.setTextViewText(R.id.widget_ring_players_value, if (running) "${s.players}/${s.maxPlayers}" else "–")
        views.setTextViewText(R.id.widget_ring_players_label, t("玩家"))

        // 右侧文字：已运行 / 磁盘
        views.setTextViewText(R.id.widget_uptime_label, t("已运行"))
        views.setTextViewText(R.id.widget_uptime_value, if (running && s.uptimeMs > 0) formatUptime(s.uptimeMs) else "–")
        views.setTextViewText(R.id.widget_disk_label, t("磁盘"))
        views.setTextViewText(R.id.widget_disk_value, s.diskText)

        // 启停圆按钮
        when {
            s.inst == null || s.state == InstanceState.STARTING || s.state == InstanceState.STOPPING -> {
                views.setViewVisibility(R.id.widget_action, View.GONE)
            }
            running -> {
                views.setViewVisibility(R.id.widget_action, View.VISIBLE)
                views.setInt(R.id.widget_action, "setBackgroundResource", R.drawable.widget_btn_stop)
                views.setImageViewResource(R.id.widget_action, R.drawable.ic_widget_stop)
                views.setOnClickPendingIntent(R.id.widget_action, actionIntent(app, widgetId, ACTION_STOP))
            }
            else -> { // STOPPED / CRASHED
                views.setViewVisibility(R.id.widget_action, View.VISIBLE)
                views.setInt(R.id.widget_action, "setBackgroundResource", R.drawable.widget_btn)
                views.setImageViewResource(R.id.widget_action, R.drawable.ic_widget_play)
                views.setOnClickPendingIntent(R.id.widget_action, actionIntent(app, widgetId, ACTION_START))
            }
        }

        val cfg = s.inst?.config
        val bottom = if (cfg != null) {
            "${cfg.type.display} ${cfg.mcVersion} · " + t("端口 %s", cfg.port)
        } else {
            t("点击卡片打开应用")
        }
        views.setTextViewText(R.id.widget_bottom_line, bottom)
        return views
    }

    private fun actionIntent(ctx: Context, widgetId: Int, action: String): PendingIntent =
        PendingIntent.getBroadcast(
            ctx, widgetId * 4 + if (action == ACTION_STOP) 2 else 1,
            Intent(ctx, WidgetActionReceiver::class.java).apply {
                this.action = action
                putExtra(EXTRA_WIDGET_ID, widgetId)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    // ---------------- 绘制与格式化 ----------------

    /** 画圆环位图（轨道 + 圆头进度弧），尺寸以 dp 计 */
    private fun ringBitmap(ctx: Context, frac: Float, color: Int, diameterDp: Int, strokeDp: Int): Bitmap {
        val density = ctx.resources.displayMetrics.density.coerceIn(1f, 2.5f)
        val size = (diameterDp * density).toInt().coerceAtLeast(32)
        val stroke = strokeDp * density
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeWidth = stroke
        }
        val inset = stroke / 2f
        val rect = RectF(inset, inset, size - inset, size - inset)
        val center = size / 2f
        val radius = (size - stroke) / 2f
        p.color = ctx.getColor(R.color.widget_track)
        c.drawCircle(center, center, radius, p)
        if (frac > 0.002f) {
            p.color = color
            c.drawArc(rect, -90f, 360f * frac.coerceIn(0f, 1f), false, p)
        }
        return bmp
    }

    /** 运行时长：秒 / 分 / 小时 / 天 / 个月 / 年，带单位，不会看成钟点 */
    fun formatUptime(ms: Long): String {
        val total = (ms / 1000).coerceAtLeast(0)
        val d = total / 86400
        val h = total % 86400 / 3600
        val m = total % 3600 / 60
        val s = total % 60
        return when {
            d >= 365 -> t("%s 年 %s 个月", d / 365, (d % 365) / 30)
            d >= 30 -> t("%s 个月 %s 天", d / 30, d % 30)
            d >= 1 -> if (h > 0) t("%s 天 %s 小时", d, h) else t("%s 天", d)
            h >= 1 -> if (m > 0) t("%s 小时 %s 分", h, m) else t("%s 小时", h)
            m >= 1 -> if (s > 0) t("%s 分 %s 秒", m, s) else t("%s 分", m)
            else -> t("%s 秒", s)
        }
    }

    /**
     * 实例目录占用（磁盘）。
     *
     * 扫描会遍历整个世界目录，不能在 onUpdate / 主线程里做（会拖到桌面"无法添加小部件"）：
     * 只读缓存（60 秒有效），过期时起后台线程扫描，扫完再刷新小组件；首次还没结果时显示 "–"。
     */
    private fun diskText(app: Context, instanceId: String): String {
        val now = System.currentTimeMillis()
        val cached = diskCache[instanceId]
        if (cached != null && now - cached.at < 60_000) return StorageUsage.formatBytes(cached.bytes)
        if (diskScanning.add(instanceId)) {
            Thread {
                try {
                    val bytes = runCatching { StorageUsage.scan(app, instanceId).total }.getOrDefault(0L)
                    diskCache[instanceId] = DiskCache(bytes, System.currentTimeMillis())
                } finally {
                    diskScanning.remove(instanceId)
                }
                runCatching { updateAll(app) }
            }.apply { isDaemon = true; name = "widget-disk-scan" }.start()
        }
        return if (cached != null) StorageUsage.formatBytes(cached.bytes) else "–"
    }
}
