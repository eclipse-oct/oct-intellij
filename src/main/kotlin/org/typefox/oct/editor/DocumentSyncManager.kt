package org.typefox.oct.editor

import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.event.DocumentEvent
import com.intellij.openapi.editor.event.DocumentListener
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import org.typefox.oct.*
import org.typefox.oct.messageHandlers.OCTMessageHandler
import java.util.concurrent.CompletableFuture

/**
 * Synchronizes documents with the service process through the versioned document protocol
 * (`document/open`, `document/applyEdit`, ...), see "Document synchronization" in the Readme of
 * open-collaboration-service-process.
 *
 * Every synced [Document] is tracked once, with one change listener and one version counter, however
 * many editors show it. All state is only touched on the EDT: document changes are reported from the
 * change listener, which runs inside the write action, and the requests of the service process are
 * handled with [ApplicationManager.invokeLater]. Swing's event queue is FIFO, so `document/applyEdit`
 * and `document/getBuffer` are handled in the order they arrived, as the protocol requires.
 */
class DocumentSyncManager(
    private val octService: OCTMessageHandler.OCTService,
    private val project: Project
) : Disposable {

    private val tracked: MutableMap<String, TrackedDocument> = mutableMapOf()
    private val pendingSelections: MutableSet<Editor> = mutableSetOf()
    private val reopenCounts: MutableMap<String, Int> = mutableMapOf()
    private var nextOpenId = 1
    private var disposed = false

    /**
     * Starts syncing [document] as [path], unless it is already synced. If the path is synced with
     * another [Document] (the file was reloaded or recreated), the new one replaces it.
     */
    fun track(path: String, document: Document) {
        runOnEdt {
            if (disposed) return@runOnEdt
            val existing = tracked[path]
            if (existing?.document === document) return@runOnEdt
            if (existing != null) {
                // document/open replaces the document in the service process, no close needed
                Disposer.dispose(existing)
            }
            open(path, document)
        }
    }

    /**
     * Stops syncing [path].
     */
    fun untrack(path: String) {
        runOnEdt {
            val existing = tracked[path] ?: return@runOnEdt
            Disposer.dispose(existing)
            send("document/close", path) { octService.closeTextDocument(CloseTextDocumentParams(path)) }
        }
    }

    private fun open(path: String, document: Document, reopenCount: Int = 0) {
        val trackedDocument = TrackedDocument(path, document, nextOpenId++)
        tracked[path] = trackedDocument
        reopenCounts[path] = reopenCount
        Disposer.register(this, trackedDocument)
        document.addDocumentListener(trackedDocument, trackedDocument)
        send("document/open", path) {
            octService.openTextDocument(
                OpenTextDocumentParams(path, trackedDocument.openId, document.text, trackedDocument.version, "\n")
            )
        }
    }

    /**
     * Handles `document/applyEdit`. Called on the message-reader thread of lsp4j, which must not block.
     */
    fun applyEdit(params: ApplyEditParams): CompletableFuture<ApplyEditResult> = onEdtInOrder { applyEditNow(params) }

    /**
     * Handles `document/getBuffer`, queued behind every `document/applyEdit` received before it.
     */
    fun getBuffer(params: GetBufferParams): CompletableFuture<DocumentBuffer?> = onEdtInOrder {
        val trackedDocument = tracked[params.path]
        if (disposed || trackedDocument == null || trackedDocument.openId != params.openId) {
            null
        } else {
            DocumentBuffer(trackedDocument.document.text, trackedDocument.version)
        }
    }

    private fun applyEditNow(params: ApplyEditParams): ApplyEditResult {
        val trackedDocument = tracked[params.path]
        if (disposed || trackedDocument == null || trackedDocument.openId != params.openId) {
            return ApplyEditResult(ApplyEditResult.NOT_OPEN)
        }
        if (trackedDocument.version != params.baseVersion) {
            return ApplyEditResult(ApplyEditResult.OUTDATED)
        }
        val document = trackedDocument.document
        // Rejecting an edit that does not fit is an error, never `outdated`: the edit would be retried forever
        validateChanges(params.changes, document.textLength)
        if (!document.isWritable) {
            throw IllegalStateException("Document ${params.path} is not writable")
        }

        val before = document.immutableCharSequence
        val events = mutableListOf<DocumentEvent>()
        trackedDocument.collected = events
        var failure: Throwable? = null
        try {
            WriteCommandAction.runWriteCommandAction(project, "Remote Edit", null, {
                // Back to front, so that each change still addresses the buffer as it was before any of them.
                // For inserts at the same offset this also keeps their order.
                for (change in params.changes.asReversed()) {
                    document.replaceString(
                        change.startOffset,
                        change.endOffset ?: change.startOffset,
                        change.text.replace("\r\n", "\n")
                    )
                }
            })
        } catch (t: Throwable) {
            failure = t
        } finally {
            trackedDocument.collected = null
        }

        if (failure == null || events.isNotEmpty()) {
            // Exactly one didChange per applied edit, sent before the answer. Also if the edit failed
            // halfway, so that the service process knows about what was changed.
            trackedDocument.version++
            trackedDocument.reportChange(toBaseChanges(before, document.immutableCharSequence, events))
        }
        if (failure != null) {
            throw failure
        }
        return ApplyEditResult(ApplyEditResult.APPLIED)
    }

    /**
     * Reports the selections of [editor], deferred until every change of the document is reported,
     * so that the offsets and the version fit together. Repeated calls before that are coalesced.
     */
    fun selectionChanged(editor: Editor) {
        if (!pendingSelections.add(editor)) return
        // Only reads, so it may also run while a modal dialog is open
        ApplicationManager.getApplication().invokeLater({
            pendingSelections.remove(editor)
            if (disposed || editor.isDisposed) return@invokeLater
            val trackedDocument = tracked.values.find { it.document === editor.document } ?: return@invokeLater
            val selections = editor.caretModel.allCarets.map { caret ->
                ClientTextSelection(
                    "", // always oneself
                    caret.selectionStart,
                    caret.selectionEnd,
                    caret.hasSelection() && caret.offset == caret.selectionStart
                )
            }
            val path = trackedDocument.path
            trackedDocument.send("document/didChangeSelection") {
                octService.didChangeTextSelection(DidChangeTextSelectionParams(path, trackedDocument.version, selections))
            }
        }, ModalityState.any())
    }

    /**
     * The service process answered an error for a message about [trackedDocument]: it does not have
     * the document open (it stops syncing a document it could not recover) or did not accept the
     * message. Open the document anew, which replaces whatever state the service process has.
     */
    private fun onDocumentError(trackedDocument: TrackedDocument) {
        runOnEdt {
            if (disposed || tracked[trackedDocument.path] !== trackedDocument) return@runOnEdt
            val reopenCount = reopenCounts[trackedDocument.path] ?: 0
            if (reopenCount >= MAX_REOPENS) {
                LOG.warn("Giving up to sync ${trackedDocument.path} after $reopenCount attempts to reopen it")
                return@runOnEdt
            }
            LOG.warn("Reopening ${trackedDocument.path} in the service process")
            Disposer.dispose(trackedDocument)
            open(trackedDocument.path, trackedDocument.document, reopenCount + 1)
        }
    }

    override fun dispose() {
        // Called when the session ends, no document/close needed. Tracked documents are child disposables.
        disposed = true
        tracked.clear()
        pendingSelections.clear()
    }

    private inner class TrackedDocument(val path: String, val document: Document, val openId: Int) :
        DocumentListener, Disposable {

        /** Only changed on the EDT */
        var version = 0

        /** Set while an edit of the service process is applied: its changes are collected instead of reported */
        var collected: MutableList<DocumentEvent>? = null

        override fun documentChanged(event: DocumentEvent) {
            val collected = collected
            if (collected != null) {
                collected.add(event)
                return
            }
            version++
            reportChange(
                listOf(TextDocumentInsert(event.offset, event.offset + event.oldLength, event.newFragment.toString()))
            )
        }

        fun reportChange(changes: List<TextDocumentInsert>) {
            send("document/didChange") {
                octService.didChangeTextDocument(DidChangeTextDocumentParams(path, version, changes))
            }
        }

        fun send(method: String, request: () -> CompletableFuture<*>) {
            this@DocumentSyncManager.send(method, path, request)?.exceptionally {
                onDocumentError(this)
                null
            }
        }

        override fun dispose() {
            // The listener is removed with this disposable
            if (tracked[path] === this) {
                tracked.remove(path)
            }
        }
    }

    /**
     * Sends a request and logs its error. lsp4j writes a request when it is called, so requests go
     * out in the order of the calls.
     */
    private fun send(method: String, path: String, request: () -> CompletableFuture<*>): CompletableFuture<*>? {
        return try {
            request().whenComplete { _, error ->
                if (error != null) {
                    LOG.warn("$method for $path failed: ${error.message}")
                }
            }
        } catch (t: Throwable) {
            // e.g. the service process has exited
            LOG.warn("Could not send $method for $path", t)
            null
        }
    }

    private fun <T> onEdtInOrder(action: () -> T): CompletableFuture<T> {
        val result = CompletableFuture<T>()
        // The default (non-modal) modality: documents must not be written while a modal dialog is open.
        // The service process then times out and reads the buffer, and handles both late answers.
        ApplicationManager.getApplication().invokeLater({
            try {
                result.complete(action())
            } catch (t: Throwable) {
                LOG.warn("Failed to handle a request of the service process", t)
                result.completeExceptionally(t)
            }
        }, ModalityState.nonModal())
        return result
    }

    private fun runOnEdt(action: () -> Unit) {
        val application = ApplicationManager.getApplication()
        if (application.isDispatchThread) {
            action()
        } else {
            application.invokeLater(action, ModalityState.nonModal())
        }
    }

    companion object {
        private val LOG = logger<DocumentSyncManager>()
        private const val MAX_REOPENS = 3

        /**
         * Checks that the changes are sorted, do not overlap and fit a buffer of [length].
         */
        fun validateChanges(changes: List<TextDocumentInsert>, length: Int) {
            var previousEnd = 0
            for (change in changes) {
                val end = change.endOffset ?: change.startOffset
                require(change.startOffset >= previousEnd && end >= change.startOffset && end <= length) {
                    "Changes are not sorted, overlap or do not fit a buffer of length $length: $changes"
                }
                previousEnd = end
            }
        }

        /**
         * Turns the document events of one applied edit into changes that all address the buffer
         * [before] any of them. Applied back to front, the events already do; if something else changed
         * the document in between, the whole changed range is reported as one change.
         */
        fun toBaseChanges(before: CharSequence, after: CharSequence, events: List<DocumentEvent>): List<TextDocumentInsert> {
            val backToFront = events.zipWithNext().all { (previous, next) -> next.offset + next.oldLength <= previous.offset }
            if (backToFront) {
                return events.asReversed().map {
                    TextDocumentInsert(it.offset, it.offset + it.oldLength, it.newFragment.toString())
                }
            }
            return diff(before, after)
        }

        /**
         * One change from [before] to [after], or none if they are equal.
         */
        fun diff(before: CharSequence, after: CharSequence): List<TextDocumentInsert> {
            val maxCommon = minOf(before.length, after.length)
            var prefix = 0
            while (prefix < maxCommon && before[prefix] == after[prefix]) prefix++
            if (prefix == before.length && prefix == after.length) return emptyList()
            var suffix = 0
            while (suffix < maxCommon - prefix && before[before.length - 1 - suffix] == after[after.length - 1 - suffix]) suffix++
            return listOf(
                TextDocumentInsert(prefix, before.length - suffix, after.subSequence(prefix, after.length - suffix).toString())
            )
        }
    }
}
