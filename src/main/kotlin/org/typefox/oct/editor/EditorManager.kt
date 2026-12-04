package org.typefox.oct.editor

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.invokeLater
import com.intellij.openapi.components.service
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.LogicalPosition
import com.intellij.openapi.editor.ScrollType
import com.intellij.openapi.editor.event.EditorFactoryEvent
import com.intellij.openapi.editor.event.EditorFactoryListener
import com.intellij.openapi.editor.markup.CustomHighlighterRenderer
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.ui.JBColor
import org.typefox.oct.ClientTextSelection
import org.typefox.oct.OCTSessionService
import org.typefox.oct.fileSystem.SessionPathMapper
import java.awt.Color
import java.awt.Graphics

class EditorManager(
    private val documentSync: DocumentSyncManager,
    val project: Project,
    private val pathMapper: SessionPathMapper
) :
    EditorFactoryListener {
    private val editors: MutableMap<String, Editor> = mutableMapOf()
    private val cursorDecorations: MutableMap<String, Array<PeerCursorDecoration>> = mutableMapOf()
    /** Removes the listeners of an editor when it is released */
    private val editorDisposables: MutableMap<Editor, Disposable> = mutableMapOf()

    var followingPeerId: String? = null

    init {
        // The collaboration instance can be created on a background thread, while editors and
        // the document sync are only touched on the EDT
        invokeLater { registerOpenEditors() }
    }

    private fun registerOpenEditors() {
        FileEditorManager.getInstance(project).allEditors.forEach {
            val editor: Editor? = when (it) {
                is TextEditor ->  it.editor
                is Editor -> it
                else -> {
                    println("Warn: editor is not a TextEditorWithPreview or Editor")
                    null
                }
            }
            if (editor != null) {
                registerEditor(editor)
            }
        }
    }

    override fun editorCreated(event: EditorFactoryEvent) {
        registerEditor(event.editor)
    }

    // The document stays synced when its last editor is released: a guest may still edit it, and
    // OCP has no signal for a peer closing an editor. It is synced until the session ends.
    override fun editorReleased(event: EditorFactoryEvent) {
        editorDisposables.remove(event.editor)?.let(Disposer::dispose)
        val path = octPathFromEditor(event.editor) ?: return
        if (editors[path] === event.editor) {
            clearPeerDecorations(path, event.editor)
            val otherEditor = EditorFactory.getInstance().getEditors(event.editor.document, project)
                .firstOrNull { it !== event.editor && editorDisposables.containsKey(it) }
            if (otherEditor != null) {
                editors[path] = otherEditor
            } else {
                editors.remove(path)
            }
        }
    }

    private fun registerEditor(editor: Editor) {
        if (editor.project != project || editorDisposables.containsKey(editor)) return
        val path = octPathFromEditor(editor) ?: return

        val disposable = Disposer.newDisposable("OCT editor listeners")
        // Fails once the session has ended
        if (!Disposer.tryRegister(documentSync, disposable)) return

        editors[path] = editor
        documentSync.track(path, editor.document)
        editorDisposables[editor] = disposable
        val reporter = EditorSelectionReporter(documentSync, editor)
        editor.caretModel.addCaretListener(reporter, disposable)
        editor.selectionModel.addSelectionListener(reporter, disposable)
    }

    fun updateTextSelection(path: String, selections: Array<ClientTextSelection>) {
        val editor = editors[path]

        for (selection in selections) {
            if (selection.peer == followingPeerId) {
                invokeLater {
                    val editorManager = FileEditorManager.getInstance(this.project)
                    val file = pathMapper.toVirtualFile(path) ?: return@invokeLater
                    editorManager.openFile(file, true)
                    editors[path]?.scrollingModel?.scrollTo(
                        LogicalPosition(selection.start, selection.end ?: selection.start), ScrollType.CENTER)
                }
                break
            }
        }

        if(editor != null) {
            invokeLater {
                clearPeerDecorations(path, editor)
                cursorDecorations[path] = Array(selections.size) { idx ->
                    val selection = selections[idx]
                    createPeerCursor(selection, editor)
                }
            }
        }
    }

    private fun createPeerCursor(selection: ClientTextSelection, editor: Editor): PeerCursorDecoration {
        val color = service<OCTSessionService>().currentCollaborationInstances[editor.project]!!
            .peerColors.getColor(selection.peer)
        val textLength = editor.document.textLength
        val start = selection.start.coerceIn(0, textLength)
        val end = (selection.end ?: selection.start).coerceIn(0, textLength)

        val selectionStart = minOf(start, end)
        val selectionEnd = maxOf(start, end)

        var textHighlighter: RangeHighlighter? = null
        if (selectionStart != selectionEnd) {
            val highlightColor = Color(color.red, color.green, color.blue, 50)
            textHighlighter = editor.markupModel.addRangeHighlighter(
                selectionStart,
                selectionEnd,
                HighlighterLayer.CARET_ROW + 1,
                TextAttributes(null, JBColor(highlightColor, highlightColor), null, null, 0),
                HighlighterTargetArea.EXACT_RANGE
            )
        }

        val cursorHighlighter = editor.markupModel.addRangeHighlighter(
            start,
            start,
            HighlighterLayer.CARET_ROW + 2,
            null,
            HighlighterTargetArea.EXACT_RANGE
        )
        cursorHighlighter.customRenderer = PeerCaretHighlighterRenderer(color)

        return PeerCursorDecoration(cursorHighlighter, textHighlighter)
    }

    private fun clearPeerDecorations(path: String, editor: Editor) {
        cursorDecorations.remove(path)?.forEach { decoration ->
            editor.markupModel.removeHighlighter(decoration.cursorHighlighter)
            decoration.textHighlighter?.let(editor.markupModel::removeHighlighter)
        }
    }

    private fun octPathFromEditor(editor: Editor): String? =
        editor.virtualFile?.let { pathMapper.toProtocolPath(it) }

    fun followPeer(peerId: String) {
        followingPeerId = peerId
    }

    fun stopFollowing() {
        followingPeerId = null
    }

    /**
     * A guest opened [path]: sync it, even if the host has no editor for it.
     */
    fun guestOpenedEditor(path: String) {
        invokeLater {
            val file = pathMapper.toVirtualFile(path) ?: return@invokeLater
            val document = FileDocumentManager.getInstance().getDocument(file) ?: return@invokeLater
            documentSync.track(path, document)
        }
    }
}

private data class PeerCursorDecoration(
    val cursorHighlighter: RangeHighlighter,
    val textHighlighter: RangeHighlighter?
)

private class PeerCaretHighlighterRenderer(private val color: Color) : CustomHighlighterRenderer {
    override fun paint(editor: Editor, highlighter: RangeHighlighter, g: Graphics) {
        val offset = highlighter.startOffset.coerceIn(0, editor.document.textLength)
        val point = editor.offsetToXY(offset)
        val bottom = point.y + editor.lineHeight - 1

        g.color = color
        g.drawLine(point.x, point.y, point.x, bottom)
        g.drawLine(point.x + 1, point.y, point.x + 1, bottom)
    }
}

