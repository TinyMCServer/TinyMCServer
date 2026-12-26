package dev.tinymcserver.app.ui

import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.tinymcserver.app.core.i18n.t
import dev.tinymcserver.app.core.storage.InstanceStore
import dev.tinymcserver.app.core.widget.WidgetUpdater
import dev.tinymcserver.app.ui.theme.TinyTheme

/**
 * 添加桌面小组件时的配置页：选一个要显示的实例。
 * 用户直接返回则结果保持 RESULT_CANCELED，小组件不会被添加。
 */
class WidgetConfigActivity : ComponentActivity() {

    private var widgetId: Int = AppWidgetManager.INVALID_APPWIDGET_ID

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        widgetId = intent?.getIntExtra(
            AppWidgetManager.EXTRA_APPWIDGET_ID,
            AppWidgetManager.INVALID_APPWIDGET_ID,
        ) ?: AppWidgetManager.INVALID_APPWIDGET_ID
        // 默认取消：用户没选就退出时，系统不添加这个小组件
        setResult(RESULT_CANCELED)
        enableEdgeToEdge()
        setContent {
            TinyTheme {
                WidgetConfigScreen(
                    onCancel = { finish() },
                    onPick = { instanceId ->
                        if (widgetId != AppWidgetManager.INVALID_APPWIDGET_ID) {
                            WidgetUpdater.setBoundInstance(this, widgetId, instanceId)
                        }
                        val result = Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
                        setResult(RESULT_OK, result)
                        finish()
                    },
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WidgetConfigScreen(onCancel: () -> Unit, onPick: (String) -> Unit) {
    val ctx = LocalContext.current
    val instances = remember { runCatching { InstanceStore.load(ctx) }.getOrDefault(mutableListOf()) }
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(t("选择要显示的实例")) },
                navigationIcon = {
                    IconButton(onClick = onCancel) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = t("返回"))
                    }
                },
            )
        },
    ) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).padding(horizontal = 16.dp),
        ) {
            Text(
                t("桌面小组件会显示所选实例的状态，并可一键启动或停止。"),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp, bottom = 8.dp),
            )
            if (instances.isEmpty()) {
                Text(
                    t("还没有实例，请先在应用里创建实例。"),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(top = 24.dp),
                )
            } else {
                LazyColumn(
                    Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(vertical = 8.dp),
                ) {
                    items(instances, key = { it.id }) { inst ->
                        Card(
                            onClick = { onPick(inst.id) },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(Modifier.padding(14.dp)) {
                                Text(inst.config.name, style = MaterialTheme.typography.titleMedium)
                                Text(
                                    "${inst.config.type.display} ${inst.config.mcVersion} · " +
                                        t("端口 %s", inst.config.port),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
