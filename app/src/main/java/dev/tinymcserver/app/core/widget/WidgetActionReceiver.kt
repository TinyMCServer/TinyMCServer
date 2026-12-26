package dev.tinymcserver.app.core.widget

import android.appwidget.AppWidgetManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dev.tinymcserver.app.core.model.InstanceState
import dev.tinymcserver.app.core.server.ServerManager
import dev.tinymcserver.app.core.service.ServerService
import dev.tinymcserver.app.core.storage.InstanceStore

/** 小组件上的按钮（启动 / 停止 / 刷新）的广播处理 */
class WidgetActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext
        val widgetId = intent.getIntExtra(WidgetUpdater.EXTRA_WIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)

        if (intent.action == WidgetUpdater.ACTION_REFRESH) {
            WidgetUpdater.updateOne(app, widgetId)
            return
        }

        val instId = WidgetUpdater.boundInstanceId(app, widgetId) ?: return
        val inst = InstanceStore.load(app).firstOrNull { it.id == instId } ?: run {
            WidgetUpdater.updateOne(app, widgetId)
            return
        }
        val c = ServerManager.controller(app, inst)

        when (intent.action) {
            WidgetUpdater.ACTION_START -> {
                val st = c.state.value.state
                if (st != InstanceState.RUNNING && st != InstanceState.STARTING) {
                    // 先拉起前台服务（保活 + 看护循环），再启动实例；与控制台里的顺序一致
                    runCatching { ServerService.start(app) }
                    c.start()
                }
            }
            WidgetUpdater.ACTION_STOP -> {
                val st = c.state.value.state
                if (st == InstanceState.RUNNING || st == InstanceState.STARTING) c.requestStop()
            }
        }
        WidgetUpdater.updateOne(app, widgetId)
    }
}
