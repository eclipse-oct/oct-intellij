package org.typefox.oct.editor

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import org.typefox.oct.*
import org.typefox.oct.messageHandlers.OCTMessageHandler
import java.util.concurrent.CompletableFuture

class DocumentSyncManagerTest : BasePlatformTestCase() {

    private lateinit var service: FakeOctService
    private lateinit var sync: DocumentSyncManager

    override fun setUp() {
        super.setUp()
        service = FakeOctService()
        sync = DocumentSyncManager(service, project)
        Disposer.register(testRootDisposable, sync)
    }

    private fun openDocument(text: String, path: String = "file.txt"): Document {
        val document = EditorFactory.getInstance().createDocument(text)
        sync.track(path, document)
        return document
    }

    private fun type(document: Document, offset: Int, text: String) {
        WriteCommandAction.runWriteCommandAction(project) { document.insertString(offset, text) }
    }

    private fun <T> answer(future: CompletableFuture<T>): T {
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        assertTrue("request was not answered", future.isDone)
        return future.get()
    }

    private fun applyEdit(path: String, openId: Int, baseVersion: Int, vararg changes: TextDocumentInsert): CompletableFuture<ApplyEditResult> {
        val future = sync.applyEdit(ApplyEditParams(path, openId, baseVersion, changes.toList()))
        future.thenAccept { service.log.add("answer ${it.result}") }
        return future
    }

    fun `test open sends the text at version 0`() {
        openDocument("hello")
        val open = service.opens.single()
        assertEquals("file.txt", open.path)
        assertEquals("hello", open.text)
        assertEquals(0, open.version)
        assertEquals("\n", open.eol)
    }

    fun `test user changes are reported with consecutive versions`() {
        val document = openDocument("hello")
        type(document, 5, "!")
        type(document, 0, ">")
        assertEquals(listOf(1, 2), service.changes.map { it.version })
        assertEquals(TextDocumentInsert(5, 5, "!"), service.changes[0].changes.single())
        assertEquals(TextDocumentInsert(0, 0, ">"), service.changes[1].changes.single())
    }

    fun `test a multi-change edit is applied back to front and reported once, before the answer`() {
        val document = openDocument("hello world")
        val openId = service.opens.single().openId
        val result = answer(applyEdit("file.txt", openId, 0,
            TextDocumentInsert(0, 5, "HELLO"),
            TextDocumentInsert(6, 11, "WORLD!")))

        assertEquals(ApplyEditResult.APPLIED, result.result)
        assertEquals("HELLO WORLD!", document.text)
        val change = service.changes.single()
        assertEquals(1, change.version)
        assertEquals(listOf(TextDocumentInsert(0, 5, "HELLO"), TextDocumentInsert(6, 11, "WORLD!")), change.changes)
        assertEquals(listOf("open file.txt", "didChange 1", "answer applied"), service.log)
    }

    fun `test inserts at the same offset keep their order`() {
        val document = openDocument("ab")
        val openId = service.opens.single().openId
        answer(applyEdit("file.txt", openId, 0, TextDocumentInsert(1, null, "1"), TextDocumentInsert(1, null, "2")))
        assertEquals("a12b", document.text)
        assertEquals(listOf(TextDocumentInsert(1, 1, "1"), TextDocumentInsert(1, 1, "2")), service.changes.single().changes)
    }

    fun `test line endings are converted`() {
        val document = openDocument("")
        val openId = service.opens.single().openId
        answer(applyEdit("file.txt", openId, 0, TextDocumentInsert(0, null, "a\r\nb")))
        assertEquals("a\nb", document.text)
        assertEquals(TextDocumentInsert(0, 0, "a\nb"), service.changes.single().changes.single())
    }

    fun `test an edit for an outdated version changes nothing`() {
        val document = openDocument("hello")
        val openId = service.opens.single().openId
        val edit = applyEdit("file.txt", openId, 0, TextDocumentInsert(0, 5, "bye"))
        // The user types before the queued edit is applied
        type(document, 5, "!")

        assertEquals(ApplyEditResult.OUTDATED, answer(edit).result)
        assertEquals("hello!", document.text)
        assertEquals(listOf(1), service.changes.map { it.version })
    }

    fun `test an edit for another opening is not applied`() {
        val document = openDocument("hello")
        val openId = service.opens.single().openId
        assertEquals(ApplyEditResult.NOT_OPEN, answer(applyEdit("file.txt", openId + 1, 0, TextDocumentInsert(0, 0, "x"))).result)
        assertEquals(ApplyEditResult.NOT_OPEN, answer(applyEdit("other.txt", openId, 0, TextDocumentInsert(0, 0, "x"))).result)
        assertEquals("hello", document.text)
        assertTrue(service.changes.isEmpty())
    }

    fun `test an edit that does not fit fails without changing the document`() {
        val document = openDocument("hello")
        val openId = service.opens.single().openId
        val edit = applyEdit("file.txt", openId, 0, TextDocumentInsert(3, 10, "x"))
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        assertTrue(edit.isCompletedExceptionally)
        assertEquals("hello", document.text)
        assertTrue(service.changes.isEmpty())
    }

    fun `test getBuffer reflects an edit received before it`() {
        val document = openDocument("hello")
        val openId = service.opens.single().openId
        applyEdit("file.txt", openId, 0, TextDocumentInsert(5, null, " world"))
        val buffer = sync.getBuffer(GetBufferParams("file.txt", openId))
        assertEquals(DocumentBuffer("hello world", 1), answer(buffer))
        assertEquals("hello world", document.text)
        assertNull(answer(sync.getBuffer(GetBufferParams("file.txt", openId + 1))))
    }

    fun `test a document is tracked once however many editors show it`() {
        val document = openDocument("hello")
        sync.track("file.txt", document)
        val first = EditorFactory.getInstance().createEditor(document, project)
        val second = EditorFactory.getInstance().createEditor(document, project)
        try {
            type(document, 0, "x")
            assertEquals(1, service.opens.size)
            assertEquals(1, service.changes.size)
        } finally {
            EditorFactory.getInstance().releaseEditor(first)
            EditorFactory.getInstance().releaseEditor(second)
        }
    }

    fun `test selections are sent deferred with the version`() {
        val document = openDocument("hello")
        val editor = EditorFactory.getInstance().createEditor(document, project)
        try {
            type(document, 5, "!")
            editor.caretModel.moveToOffset(6)
            sync.selectionChanged(editor)
            sync.selectionChanged(editor)
            assertTrue(service.selections.isEmpty())
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            val selection = service.selections.single()
            assertEquals(1, selection.version)
            assertEquals(ClientTextSelection("", 6, 6, false), selection.selections.single())

            // Selected from right to left: the caret is at the start of the selection
            editor.caretModel.moveToOffset(1)
            editor.selectionModel.setSelection(1, 4)
            sync.selectionChanged(editor)
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
            assertEquals(ClientTextSelection("", 1, 4, true), service.selections.last().selections.single())
        } finally {
            EditorFactory.getInstance().releaseEditor(editor)
        }
    }

    fun `test an error answer reopens the document`() {
        val document = openDocument("hello")
        service.failChanges = true
        type(document, 5, "!")
        service.failChanges = false
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()

        assertEquals(2, service.opens.size)
        val reopen = service.opens.last()
        assertEquals("hello!", reopen.text)
        assertEquals(0, reopen.version)
        assertTrue(reopen.openId != service.opens.first().openId)

        type(document, 0, ">")
        assertEquals(1, service.changes.last().version)
    }

    fun `test a reloaded document replaces the tracked one`() {
        openDocument("hello")
        val replacement = openDocument("other")
        assertEquals(2, service.opens.size)
        type(replacement, 0, "x")
        assertEquals(1, service.changes.single().version)
    }

    fun `test diff finds the changed range`() {
        assertEquals(listOf(TextDocumentInsert(2, 3, "XY")), DocumentSyncManager.diff("abcde", "abXYde"))
        assertEquals(listOf(TextDocumentInsert(2, 2, "a")), DocumentSyncManager.diff("aa", "aaa"))
        assertEquals(emptyList<TextDocumentInsert>(), DocumentSyncManager.diff("same", "same"))
    }
}

private class FakeOctService : OCTMessageHandler.OCTService {
    val log = mutableListOf<String>()
    val opens = mutableListOf<OpenTextDocumentParams>()
    val changes = mutableListOf<DidChangeTextDocumentParams>()
    val selections = mutableListOf<DidChangeTextSelectionParams>()
    var failChanges = false

    override fun openTextDocument(params: OpenTextDocumentParams): CompletableFuture<Void> {
        log.add("open ${params.path}")
        opens.add(params)
        return CompletableFuture.completedFuture(null)
    }

    override fun closeTextDocument(params: CloseTextDocumentParams): CompletableFuture<Void> {
        log.add("close ${params.path}")
        return CompletableFuture.completedFuture(null)
    }

    override fun didChangeTextDocument(params: DidChangeTextDocumentParams): CompletableFuture<Void> {
        log.add("didChange ${params.version}")
        if (failChanges) {
            return CompletableFuture.failedFuture(IllegalStateException("not open"))
        }
        changes.add(params)
        return CompletableFuture.completedFuture(null)
    }

    override fun didChangeTextSelection(params: DidChangeTextSelectionParams): CompletableFuture<Void> {
        selections.add(params)
        return CompletableFuture.completedFuture(null)
    }

    override fun login(): CompletableFuture<String> = throw UnsupportedOperationException()
    override fun joinRoom(roomId: String): CompletableFuture<SessionData> = throw UnsupportedOperationException()
    override fun createRoom(workspace: Workspace): CompletableFuture<SessionData> = throw UnsupportedOperationException()
    override fun closeSession(): CompletableFuture<Unit> = throw UnsupportedOperationException()
    override fun getDocumentContent(path: String): CompletableFuture<FileContent?> = throw UnsupportedOperationException()
}
