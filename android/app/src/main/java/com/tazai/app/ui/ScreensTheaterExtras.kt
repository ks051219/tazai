package com.tazai.app.ui

import androidx.compose.runtime.Composable

/** 选幕页开场编辑/删除弹窗（0.1.7）：复用资料页编辑器与确认文案。 */
@Composable
fun GreetingEditDeleteDialogs(
    openings: List<String>,
    editingIndex: Int?,
    deletingIndex: Int?,
    saving: Boolean,
    onDismissEdit: () -> Unit,
    onDismissDelete: () -> Unit,
    onSaveEdit: (Int, String) -> Unit,
    onConfirmDelete: (Int) -> Unit,
) {
    val editing = editingIndex
    if (editing != null && editing in openings.indices) {
        OpeningEditorDialog(
            title = if (editing == 0) "编辑开场白 1（主开场）" else "编辑开场白 ${editing + 1}",
            initial = openings[editing],
            saving = saving,
            onDismiss = { if (!saving) onDismissEdit() },
            onSave = { text -> onSaveEdit(editing, text) },
        )
    }
    val deleting = deletingIndex
    if (deleting != null && deleting in openings.indices) {
        ConfirmDialog(
            title = "删掉开场白 ${deleting + 1}？",
            text = when {
                deleting == 0 && openings.size > 1 ->
                    "这是主开场。删掉后下一条开场白会自动顶上成为主开场，" +
                        "选幕时就没有这一条了，不能恢复。"
                openings.size == 1 ->
                    "这是最后一条开场白。删掉后选幕时不会再出现卡片开场，不能恢复。"
                else ->
                    "删掉后选幕时就没有这一条开场白了，不能恢复。"
            },
            confirmLabel = if (saving) "删除中…" else "删除",
            danger = true,
            confirmEnabled = !saving,
            onDismiss = { if (!saving) onDismissDelete() },
            onConfirm = { onConfirmDelete(deleting) },
        )
    }
}
