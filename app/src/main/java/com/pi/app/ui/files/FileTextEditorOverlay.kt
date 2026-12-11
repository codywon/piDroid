package com.pi.app.ui.files

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pi.app.ui.components.edgeSwipeBack
import com.pi.app.ui.theme.LocalAppTheme

/**
 * 文本文件就地编辑（pi-web 0.21.0 / ADR 0009）。
 *
 * 只做一屏：顶部是取消 / 保存，下面是整份文本。几点刻意保持简单：
 * - **不做增量加载**：服务端只允许编辑它整份能给出来的文件（超过 256 KiB 直接是 `editable:false`），
 *   所以这里拿到的一定是全文，不需要拼接。
 * - **不做行号与高亮**：手机上编辑一屏代码，行号会吃掉一大块可用宽度；保存后回到源码视图看高亮。
 * - **只在用户点保存时上传**，不自动保存：`base` 是打开时的哈希，磁盘被模型改过就 409，
 *   由外面提示「重新加载」，绝不覆盖别人的改动。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FileTextEditorOverlay(
    title: String,
    path: String,
    initialText: String,
    isSaving: Boolean,
    message: String?,
    onCancel: () -> Unit,
    onSave: (String) -> Unit
) {
    val theme = LocalAppTheme.current
    // 键上带 initialText：重新加载过（拿到新哈希）时，编辑缓冲跟着换成新的正文。
    var buffer by remember(path, initialText) { mutableStateOf(initialText) }
    val scrollState = rememberScrollState()

    Box(modifier = Modifier.fillMaxSize().edgeSwipeBack(onSwipeBack = onCancel)) {
        Scaffold(
            containerColor = theme.background,
            topBar = {
                TopAppBar(
                    title = {
                        Column {
                            Text(
                                text = "编辑 $title",
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Bold,
                                color = theme.textPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = path,
                                fontSize = 10.5.sp,
                                fontFamily = FontFamily.Monospace,
                                color = theme.textMuted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    },
                    navigationIcon = {
                        TextButton(onClick = onCancel, enabled = !isSaving) { Text("取消") }
                    },
                    actions = {
                        if (isSaving) {
                            CircularProgressIndicator(
                                modifier = Modifier.padding(end = 14.dp).size(16.dp),
                                strokeWidth = 1.6.dp,
                                color = theme.primary
                            )
                        } else {
                            TextButton(
                                onClick = { onSave(buffer) },
                                enabled = buffer != initialText
                            ) { Text("保存", fontWeight = FontWeight.SemiBold) }
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = theme.background)
                )
            }
        ) { padding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
            ) {
                message?.let { text ->
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = text,
                            fontSize = 11.5.sp,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                        )
                    }
                }
                BasicTextField(
                    value = buffer,
                    onValueChange = { buffer = it },
                    enabled = !isSaving,
                    textStyle = TextStyle(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.5.sp,
                        lineHeight = 18.sp,
                        color = theme.textPrimary
                    ),
                    cursorBrush = SolidColor(theme.primary),
                    modifier = Modifier
                        .fillMaxSize()
                        .background(theme.background)
                        .verticalScroll(scrollState)
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                )
            }
        }
    }
}
