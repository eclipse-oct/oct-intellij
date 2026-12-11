# Migrate document sync to the versioned service-process protocol

Status: in progress (implemented, manual tests and release open) · Started: 2026-11-27

## Problem

The plugin syncs documents through the legacy service-process messages (`awareness/openDocument`,
`awareness/updateDocument`, `awareness/updateTextSelection`). They have no acknowledgement, so the
service process takes each edit as applied the moment it sends it. If the user types before the
plugin applies a remote edit, the user's change lands in the wrong place, and the IDE and the session
diverge.

The plugin's editor code (`src/main/kotlin/org/typefox/oct/editor/`) adds bugs of its own:

- `EditorManager.updateDocument` applies a change list front to back, one `replaceString` per change.
  The changes address the document as it was before any of them, so every change after the first
  lands at a shifted offset.
- `EditorDocumentListener.syncDocument` repairs that after every change: it fetches
  `awareness/getDocumentContent` and replaces the whole document with `setText` if it differs. This
  can drop what the user just typed, moves the caret, and breaks undo.
- A listener is attached per *editor* and keyed by path, so a split view reports each change twice,
  and the second editor's listener overwrites the first's in `documentListeners`.
- `editorReleased` detaches the listener, but the service process keeps the document and keeps
  sending edits to it.

## Goal

Sync every text document through the versioned protocol of open-collaboration-tools
(`document/open`, `document/applyEdit`, …), so that edits typed during a remote change land where
they were typed and the editor is only ever changed by minimal edits.

The protocol is specified in the service-process Readme, section "Document synchronization"
(`open-collaboration-tools/packages/open-collaboration-service-process/Readme.md`), with the types in
`src/messages.ts` of that package. Background and design rationale:
`open-collaboration-tools/docs/exec-plans/active/service-process-versioned-edits.md`. That Readme is
the contract. Where this plan and the Readme disagree, the Readme wins.

Non-goals: changes to the file system integration (`OCTSessionFileSystem` keeps using
`awareness/getDocumentContent` to read files), and keeping the legacy sync as a fallback. The plugin
bundles the service process at a pinned version, so it never meets a service process without the
versioned protocol.

## Design

### Message bindings

Additions to `OCTMessageHandler.OCTService` (client → service). Each takes one data-class parameter,
which lsp4j sends by name, as the protocol requires. They are requests, so that the service process
can answer an error; the plugin never waits for the answer before it sends the next message:

```kotlin
@JsonRequest("document/open")               fun openTextDocument(params: OpenTextDocumentParams): CompletableFuture<Void>
@JsonRequest("document/close")              fun closeTextDocument(params: CloseTextDocumentParams): CompletableFuture<Void>
@JsonRequest("document/didChange")          fun didChangeTextDocument(params: DidChangeTextDocumentParams): CompletableFuture<Void>
@JsonRequest("document/didChangeSelection") fun didChangeTextSelection(params: DidChangeTextSelectionParams): CompletableFuture<Void>
```

Additions to `OCTMessageHandler` (service → client):

```kotlin
@JsonRequest("document/applyEdit") fun applyEdit(params: ApplyEditParams): CompletableFuture<ApplyEditResult>
@JsonRequest("document/getBuffer") fun getBuffer(params: GetBufferParams): CompletableFuture<DocumentBuffer?>
```

Data classes in `types.kt`, mirroring `messages.ts`: `OpenTextDocumentParams(path, openId, text,
version, eol)`, `CloseTextDocumentParams(path)`, `DidChangeTextDocumentParams(path, version,
changes)`, `DidChangeTextSelectionParams(path, version, selections)`, `ApplyEditParams(path, openId,
baseVersion, changes)`, `ApplyEditResult(result)` with `result` one of `applied` / `outdated` /
`notOpen`, `GetBufferParams(path, openId)`, and `DocumentBuffer(text, version)`. Gson omits null
fields, so `eol` can stay nullable, but the plugin always sends `"\n"`.

The legacy bindings `openDocument` and `updateDocument` (both directions) are removed. The legacy
`awareness/updateTextSelection` stays in the service → client direction: the service process uses it
for the selections of other peers.

The `error` notification of the service process carries one object `{ message, stack? }`; its handler
takes a `ServiceProcessError` instead of two strings.

### One tracked document per `Document`

A new `DocumentSyncManager` (in `editor/`, owned by `EditorManager` or `CollaborationInstance`)
replaces `documentListeners` and the `openDocument` calls:

```kotlin
class TrackedDocument(val path: String, val document: Document, val openId: Int) {
    var version = 0          // only touched on the EDT
    var applying = false     // set while an applyEdit is being applied
    val collected = mutableListOf<TextDocumentInsert>()
    val listener: DocumentListener
}
```

- `track(path, document)` is called from `registerEditor` and `guestOpenedEditor`. If the path is
  already tracked for the same `Document`, it does nothing, so split views and reopened editors
  share one listener and one version. Otherwise, it takes the next `openId` from a counter of the
  manager, attaches the listener, and sends `document/open` with the document's text, `version = 0`
  and `eol = "\n"`.
- The version is the plugin's own counter. `Document.modificationStamp` does not go up by exactly
  one per change and cannot be used.
- `untrack(path)` detaches the listener and sends `document/close`. It only runs when the session
  ends and when the file is deleted or its `Document` is replaced. It does not run in
  `editorReleased`: a guest may still have the document open, and OCP has no "editor closed" signal,
  so the service process would keep editing a document the plugin no longer follows.
  If a path is tracked with a *different* `Document` (the file was reloaded or recreated), untrack the
  old one and track the new one. The new `openId` makes the service process discard edits that were
  meant for the old one.

### Reporting changes

The listener's `documentChanged` runs on the EDT inside the write action:

- When `applying` is false, increment `version` and send `document/didChange` right away with one
  change `(offset, offset + oldFragment.length, newFragment)`. Every change is reported this way:
  typing, undo, reformat, other plugins, and `setText` on reload.
- When `applying` is true, append the change to `collected` instead (see below).

### `document/applyEdit`

lsp4j calls the handler on its message-reader thread. The handler must not block that thread (see
the comment on `EditorManager.updateDocument`): it creates a `CompletableFuture`, queues the work
with `invokeLater`, and returns the future. On the EDT:

1. If the path is not tracked, or its `openId` differs from `params.openId`, complete with `notOpen`.
2. If `version != params.baseVersion`, complete with `outdated`.
3. Otherwise, in one `WriteCommandAction`, set `applying = true` and apply `params.changes` **back to
   front** (sorted by descending `startOffset`) with `replaceString`. Each change then still addresses
   the original document.
4. Set `applying = false`, increment `version` once, and send **one** `document/didChange` with
   `version = baseVersion + 1` and the collected changes, sorted ascending. When applied back to
   front, their offsets already address the original document.
5. Only then complete the future with `applied`. lsp4j writes a request synchronously when the
   proxy is called and writes a response on the thread that completes its future, so the service
   process receives the `didChange` before the answer.
6. If the write throws (e.g. a read-only document), complete the future exceptionally. Never answer
   `outdated` for an edit that was not outdated, or the service process retries it forever.

Swing's event queue is FIFO and lsp4j hands over requests in order, so edits are applied in the
order they arrived. With the default modality, `invokeLater` waits while a modal dialog is open. The
service process then times out, asks for the buffer, and receives both answers late but in order,
which it handles without loss. Do not use `ModalityState.any()` to write documents.

### `document/getBuffer`

Queued with `invokeLater` like `applyEdit`, so it is answered after every edit received before it.
It completes with `DocumentBuffer(document.text, version)`, or `null` if the path is not tracked or
the `openId` differs. Text and version are read together on the EDT.

### Selections

`EditorCaretListener` and `EditorSelectionListener` no longer send in the listener. The caret can
move while a document change is being processed, before the change has been reported. They schedule
one `invokeLater` per editor, which coalesces repeated events. It reads the caret and selection
offsets and the tracked document's `version` together and sends `document/didChangeSelection`.

### Errors from the service process

The service process answers a `document/didChange` or `document/didChangeSelection` with an error if
it does not have the document open, which also happens when it gave up recovering it after failed
`document/getBuffer` retries. The plugin then opens the document anew (new `openId`, current text,
version 0), at most three times per path, and only for the opening the error was about. Errors of
`document/open` and `document/close` are only logged.

### Removed

- `EditorManager.updateDocument` and its `awareness/updateDocument` handler. The service process no
  longer sends it once the plugin uses `document/open`.
- `EditorDocumentListener.sendUpdates`, `isSyncing` and `syncDocument`, the `getDocumentContent` +
  `setText` resync.
- The `documentListeners` map in `EditorManager`.

## Steps

1. **Service process.** Build the plugin against the `jiden/improve-service-process-sync` branch of
   open-collaboration-tools. `gradle.properties` already sets `org.typefox.oct-project-path`, so
   `copyLocalExecutableToResources` runs `npm run create:executable` in the local checkout. Run
   `npm ci && npm run build` there first.
2. **Types and bindings:** the data classes in `types.kt` and the new methods in
   `OCTMessageHandler`. Check with `traceMessages` (commented out in `OCTServiceProcess`) that the
   parameters go out as a JSON object, not wrapped in an array.
3. **`DocumentSyncManager`** with tracking, the change listener, `applyEdit` and `getBuffer`. Wire
   `registerEditor`, `editorReleased` and `guestOpenedEditor` to it, and untrack everything when the
   collaboration instance is disposed.
4. **Selections:** deferred, versioned `didChangeSelection`.
5. **Remove** the legacy document sync listed above.
6. **Tests.** The repo has no test source set yet. Add `src/test/kotlin` with the IntelliJ Platform
   test framework (`BasePlatformTestCase`) and test `DocumentSyncManager` against a fake `OCTService`:
   - a multi-change edit is applied back to front and reported as one `didChange`, before the answer;
   - an edit for an outdated `baseVersion` or a stale `openId` changes nothing;
   - a split view (two editors on one `Document`) reports each change once;
   - `getBuffer` after a queued `applyEdit` reflects it.
7. **Manual tests** with two IntelliJ instances, or IntelliJ and VS Code, against a local server:
   - both sides type rapidly at nearby positions: they converge, and nobody's text moves;
   - type while the other side pastes a large block;
   - split view on both sides;
   - the host has a file open without an editor, which a guest opened (`guestOpenedEditor`);
   - close and reopen an editor during a session, and revert a file from disk;
   - a modal dialog open on one side while the other side edits;
   - undo after a remote edit: decide whether remote edits belong in the undo stack (see open
     questions).
8. **Release:** bump `octServiceProcessVersion` to the first service-process release with the
   versioned protocol (`service-process-v0.4.0`) and release the plugin together with it. The
   plugin does not work with 0.3.1 any more. `downloadServiceProcessExecutables` writes a
   `service-process-version` marker next to the binaries, so changing the version downloads them
   again instead of keeping the old ones.

## Open questions

- Should remote edits be undoable by the local user? `WriteCommandAction` puts them in the undo
  stack, as today. VS Code keeps them in the stack too, but undoing someone else's edit is surprising.
  `UndoUtil.disableUndoIn` or a non-undoable command group would avoid it.
- Do bulk updates (e.g. reformatting a large file, `DocumentBulkUpdateListener`) still deliver one
  `documentChanged` per change? Verify in the IDE. If not, report the whole range as one change.
- Should `editorReleased` send `document/close` once neither an editor nor a guest needs the document?
  This needs an "editor closed" signal in OCP, which does not exist yet.

## Progress log

- 2026-11-27 — Plan written from a review of `EditorManager`, `EditorListeners` and
  `OCTMessageHandler` against the versioned protocol of open-collaboration-tools.
- 2026-12-04 — Steps 2–6 done, against `jiden/improve-service-process-sync`, where the client →
  service `document/*` messages became requests. Changes to the design above: the bindings are
  `@JsonRequest`s, an error answer reopens the document, the `error` notification takes an object,
  and the binary download is keyed by version. `DocumentSyncManager` lives in `editor/` and is
  owned by `CollaborationInstance`, which forwards `applyEdit` and `getBuffer` to it. The changes
  of an applied edit are taken from the collected document events; if something else changed the
  document during the edit, one change covering the whole changed range is reported instead.
  Selections report every caret. Not done: untracking a deleted or renamed file.
