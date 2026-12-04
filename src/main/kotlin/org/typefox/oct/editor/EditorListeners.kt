package org.typefox.oct.editor

import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.event.CaretEvent
import com.intellij.openapi.editor.event.CaretListener
import com.intellij.openapi.editor.event.SelectionEvent
import com.intellij.openapi.editor.event.SelectionListener

/**
 * Reports the carets and selections of an editor. The caret can move while a document change is being
 * processed, before the change has been reported, so the selections are not read here but deferred by
 * [DocumentSyncManager.selectionChanged].
 */
class EditorSelectionReporter(private val documentSync: DocumentSyncManager, private val editor: Editor) :
    CaretListener, SelectionListener {

    override fun caretPositionChanged(event: CaretEvent) = documentSync.selectionChanged(editor)

    override fun caretAdded(event: CaretEvent) = documentSync.selectionChanged(editor)

    override fun caretRemoved(event: CaretEvent) = documentSync.selectionChanged(editor)

    override fun selectionChanged(event: SelectionEvent) = documentSync.selectionChanged(editor)
}
