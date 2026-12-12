package com.oea.launcher.miniapps

import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.provider.DocumentsContract

/**
 * The folder side of Console's file manager: what OEA is allowed to read, and how
 * a document tree is walked.
 *
 * ## Why the Storage Access Framework, and not storage permission
 *
 * There is no permission that lets an app read the filesystem on a modern Android
 * that a store will accept. What there is, is SAF: the user points at a folder
 * once, Android hands the app a URI and a grant that survives reboots, and the app
 * reads that tree through `DocumentsContract` forever after. That is exactly the
 * model a file manager runs on, and it is why this file exists rather than a
 * legacy absolute-path listing, which returns nothing on Android 11+ and gets the
 * app rejected on the store.
 *
 * The user's instruction was to build this properly rather than reduce scope, so
 * the tree is a first-class thing here: it can be added, remembered, browsed,
 * renamed in place, and released. Nothing needs to be downloaded or installed —
 * the framework is part of Android.
 *
 * ## What a root is
 *
 * A [Root] is one granted tree. Its URI is a `content://…/tree/…/document/…` and
 * the document id inside it is the key the provider uses to find children. Two
 * providers are common on a phone — `com.android.externalstorage.documents` (the
 * real shared storage) and `com.android.providers.downloads.documents` — and both
 * are reachable from the system picker, so nothing here is provider-specific.
 *
 * ## Credibility
 *
 * Browsing is only ever *reading*. The one destructive operation, delete, goes
 * through [DocumentsContract.deleteDocument] and is reported with its real result
 * — and where a provider refuses, the caller is told rather than shown a lie.
 */
internal object OeaStorage {

    /** One granted folder tree, as remembered by the launcher. */
    data class Root(
        val uri: String,
        val label: String,
        /** True when this is the device's whole shared storage, not a subfolder. */
        val isPrimary: Boolean = false
    ) {
        fun toUri(): Uri? = runCatching { Uri.parse(uri) }.getOrNull()
    }

    /** One entry inside a tree. */
    data class Entry(
        val uri: Uri,
        val name: String,
        val mime: String,
        val size: Long,
        val lastModified: Long,
        val isDirectory: Boolean,
        /** Document id, needed to build the child URI. */
        val documentId: String
    ) {
        /**
         * What this entry is, decided from its bytes when it is cheap to do so.
         *
         * Only files are sniffed, and the caller decides when to afford it: a
         * folder listing of two hundred entries should not open two hundred
         * streams. [OeaFileKinds.decide] copes with a null header by falling back
         * to the provider's type and then the name.
         */
        fun verdict(head: ByteArray? = null): OeaFileKinds.Verdict =
            OeaFileKinds.decide(name, mime.takeIf { it.isNotBlank() }, head)
    }

    /** How much of the file is read to identify it. Enough for every signature. */
    const val SNIFF_BYTES = 512

    // ------------------------------------------------------------------ the picker

    /**
     * The intent that asks the user for a folder.
     *
     * `FLAG_GRANT_PERSISTABLE_URI_PERMISSION` is what makes the grant survive the
     * activity, and it is the flag most apps forget: without it the URI works
     * until the app is killed and then throws `SecurityException`, which reads to
     * a user as "the file manager lost my folders".
     */
    fun pickerIntent(): Intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
        addFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
        )
    }

    /**
     * Turns the result of [pickerIntent] into a [Root], taking the grant, or null
     * when the user cancelled.
     *
     * The label is read from the document itself where the provider offers one, so
     * a granted folder shows "Download" rather than a wall of percent-encoding.
     */
    fun adopt(context: Context, data: Intent?): Root? {
        val uri = data?.data ?: return null
        return adoptUri(
            context,
            uri,
            writable = data.flags and Intent.FLAG_GRANT_WRITE_URI_PERMISSION != 0
        )
    }

    /**
     * Adopts a tree URI that arrived some other way than the picker — another app's
     * `OPEN_DOCUMENT_TREE` or a directory `VIEW`.
     *
     * The grant in that case belongs to the sending activity, and
     * `takePersistableUriPermission` only succeeds when the sender asked for it to be
     * persistable. So this can legitimately fail, and failing is reported rather than
     * swallowed: a folder that silently is not kept is a folder the user believes
     * they added.
     */
    fun adoptUri(context: Context, uri: Uri, writable: Boolean = true): Root? {
        val take = (if (writable) {
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        } else {
            Intent.FLAG_GRANT_READ_URI_PERMISSION
        })
        val taken = runCatching {
            context.contentResolver.takePersistableUriPermission(uri, take)
            true
        }.getOrDefault(false)
        if (!taken) {
            // A provider that does not support persistence still gives a usable
            // session grant. Say so by returning null rather than pretending it is
            // permanent — the caller tells the user to try another folder.
            return null
        }
        val label = documentName(context, uri)
            ?: Uri.decode(uri.lastPathSegment.orEmpty()).substringAfterLast(':').ifBlank { "Folder" }
        return Root(uri.toString(), label, isPrimary = isPrimaryTree(uri))
    }

    /** Re-takes a grant for a root remembered from a previous run, or false. */
    fun reattach(context: Context, root: Root): Boolean = runCatching {
        val uri = root.toUri() ?: return false
        context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        true
    }.getOrDefault(false)

    /** Drops the grant. The root survives in the list; it just needs permission again. */
    fun release(context: Context, root: Root): Boolean = runCatching {
        val uri = root.toUri() ?: return false
        context.contentResolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        true
    }.getOrDefault(false)

    /**
     * True when the tree is the whole of shared storage.
     *
     * The primary volume's document id is `primary:` — everything else is a
     * subfolder or a removable card. Used only to label the root honestly, never
     * to widen what can be read.
     */
    private fun isPrimaryTree(uri: Uri): Boolean = runCatching {
        val id = DocumentsContract.getTreeDocumentId(uri)
        id.trimEnd(':').isEmpty() || id.equals("primary:", ignoreCase = true) ||
            (id.endsWith(":") && id.count { it == ':' } == 1 && id.substringBefore(':').isNotEmpty())
    }.getOrDefault(false)

    // ------------------------------------------------------------------ reading

    /** The document URI for the tree's own root folder. */
    fun treeRoot(uri: Uri): Uri? = runCatching { DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri)) }.getOrNull()

    /**
     * The document id of a folder URI, e.g. `primary:Download/Books`.
     *
     * It is also the closest thing to a real path a Storage Access Framework provider
     * exposes, with its volume prefix intact, which is what
     * [OeaFileCategory.looksLikeDownloadFolder] is given. A display name cannot serve
     * that purpose: the name of `/storage/emulated/0/Download` is whatever the user's
     * file manager calls its root ("Internal storage"), so classifying by it put every
     * plain download in "Other" and left the Downloads tile reading Empty.
     *
     * Blank ids are treated as absent — a guessed path is how a file ends up in the
     * wrong category.
     */
    fun documentIdOf(uri: Uri): String? = runCatching {
        DocumentsContract.getDocumentId(uri)
    }.getOrNull()?.takeIf { it.isNotBlank() }

    /** The display name of one document, or null when the provider will not say. */
    fun documentName(context: Context, uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    }.getOrNull()

    /**
     * Lists the children of [folder] inside [tree], folders first, then names.
     *
     * Folders first is not decoration: a browser where folders are scattered among
     * two hundred files is unusable, and every file manager on every platform does
     * this for that reason.
     *
     * Returns null when the provider refused the query — the caller says so rather
     * than showing an empty folder, because "empty" and "not allowed" look
     * identical and mean opposite things.
     */
    fun list(context: Context, tree: Uri, folder: Uri): List<Entry>? = runCatching {
        val id = DocumentsContract.getDocumentId(folder)
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
        val out = ArrayList<Entry>()
        context.contentResolver.query(children, projection, null, null, null)?.use { c: Cursor ->
            while (c.moveToNext()) {
                val childId = c.getString(0) ?: continue
                val name = c.getString(1) ?: continue
                val mime = c.getString(2).orEmpty()
                // A provider may hide the size; -1 means "not reported" and 0 would
                // claim an empty file, so it is kept as -1 and shown as unknown.
                val size = if (c.isNull(3)) -1L else c.getLong(3)
                val modified = if (c.isNull(4)) 0L else c.getLong(4)
                out.add(
                    Entry(
                        uri = DocumentsContract.buildDocumentUriUsingTree(tree, childId),
                        name = name,
                        mime = mime,
                        size = size,
                        lastModified = modified,
                        isDirectory = mime == DocumentsContract.Document.MIME_TYPE_DIR,
                        documentId = childId
                    )
                )
            }
        }
        out.sortWith(compareByDescending<Entry> { it.isDirectory }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name })
        out
    }.getOrNull()

    /** The folder a document lives in, for a back button that walks up the tree. */
    fun parentOf(context: Context, tree: Uri, folder: Uri): Uri? = runCatching {
        val id = DocumentsContract.getDocumentId(folder)
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        if (id == rootId) return null
        // `DocumentsContract` has no parent API that every provider honours, so the
        // parent id is derived from the id and then verified to exist: a folder
        // that cannot be found is a root, whatever its id looks like.
        val parentId = id.substringBeforeLast('/', missingDelimiterValue = "")
            .ifEmpty { id.substringBeforeLast(':') + ":" }
            .ifEmpty { rootId }
        val candidate = DocumentsContract.buildDocumentUriUsingTree(tree, parentId)
        val exists = runCatching {
            context.contentResolver.query(candidate, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null)
                ?.use { it.moveToFirst() } == true
        }.getOrDefault(false)
        if (exists) candidate else DocumentsContract.buildDocumentUriUsingTree(tree, rootId)
    }.getOrNull()

    /**
     * Reads the first [SNIFF_BYTES] of a file, or null when it cannot be read.
     *
     * Never throws: a file with no read grant, a provider that has gone away and a
     * zero-byte file all return null, and every caller treats null as "no header
     * evidence" rather than as an error.
     */
    fun head(context: Context, uri: Uri): ByteArray? = runCatching {
        context.contentResolver.openInputStream(uri)?.use { stream ->
            val buffer = ByteArray(SNIFF_BYTES)
            var total = 0
            while (total < buffer.size) {
                val read = stream.read(buffer, total, buffer.size - total)
                if (read <= 0) break
                total += read
            }
            if (total == 0) null else buffer.copyOf(total)
        }
    }.getOrNull()

    // ------------------------------------------------------------------ changing

    /**
     * Deletes [uri], returning the provider's real answer.
     *
     * The return value matters: a SAF delete either happened or threw, and this
     * reports which, so the file manager can refresh only on a true success
     * instead of removing a row that is still on disk.
     */
    fun delete(context: Context, uri: Uri): Boolean = runCatching {
        DocumentsContract.deleteDocument(context.contentResolver, uri)
    }.getOrDefault(false)

    /**
     * Renames [uri] in place.
     *
     * Allowed by most providers; refused by a few (the downloads provider in
     * particular). Returns false rather than throwing so the caller can say which.
     */
    fun rename(context: Context, uri: Uri, name: String): Boolean = runCatching {
        DocumentsContract.renameDocument(context.contentResolver, uri, name) != null
    }.getOrDefault(false)

    /**
     * Creates a folder inside [parent], returning its URI, or null.
     *
     * The MIME type is what tells a provider to make a directory: there is no
     * "createFolder" call, only `createDocument` with the directory type. A
     * provider that refuses (many cloud providers do) returns null rather than
     * throwing, so the caller can say which provider said no instead of the app
     * dying on a tap.
     */
    fun createFolder(context: Context, parent: Uri, name: String): Uri? = runCatching {
        val clean = safeName(name) ?: return@runCatching null
        DocumentsContract.createDocument(
            context.contentResolver,
            parent,
            DocumentsContract.Document.MIME_TYPE_DIR,
            clean
        )
    }.getOrNull()

    /**
     * Copies [source] into [targetFolder], returning the new document or null.
     *
     * The copy is done by streaming: `DocumentsContract.copyDocument` exists but is
     * unsupported on enough providers (and on enough Android versions) that relying
     * on it means a copy button that does nothing on half of phones. Reading and
     * writing through the resolver works everywhere a folder can be listed, which
     * is the same set of providers this browser can browse at all.
     *
     * [onProgress] receives bytes written so far, and is called from the caller's
     * thread — the caller is expected to be on a worker already.
     */
    fun copy(
        context: Context,
        source: Uri,
        targetFolder: Uri,
        onProgress: ((Long) -> Unit)? = null
    ): Uri? = runCatching {
        val resolver = context.contentResolver
        val name = documentName(context, source) ?: return@runCatching null
        val mime = resolver.getType(source) ?: "application/octet-stream"
        val created = DocumentsContract.createDocument(resolver, targetFolder, mime, name)
            ?: return@runCatching null
        transfer(resolver, source, created, onProgress) ?: return@runCatching null
        created
    }.getOrNull()

    /**
     * Moves [source] into [targetFolder], returning the new document or null.
     *
     * Tried as `DocumentsContract.moveDocument` first, because a provider that
     * supports it moves without touching the bytes — which is what makes moving a
     * 3 GB video instant. When the provider refuses, this falls back to copy and
     * delete, and only reports success if the copy finished.
     */
    fun move(context: Context, source: Uri, targetFolder: Uri): Uri? {
        val direct = runCatching {
            DocumentsContract.moveDocument(
                context.contentResolver,
                source,
                parentOf(context, targetFolder, targetFolder) ?: targetFolder,
                targetFolder
            )
        }.getOrNull()
        if (direct != null) return direct
        val copied = copy(context, source, targetFolder) ?: return null
        return if (delete(context, source)) copied else null
    }

    /** Streams [from] into [to], returning the byte count, or null on any failure. */
    private fun transfer(
        resolver: android.content.ContentResolver,
        from: Uri,
        to: Uri,
        onProgress: ((Long) -> Unit)?
    ): Long? = runCatching {
        val input = resolver.openInputStream(from) ?: return@runCatching null
        val output = resolver.openOutputStream(to) ?: run { input.close(); return@runCatching null }
        input.use { source ->
            output.use { sink ->
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException("Cancelled")
                    val read = source.read(buffer)
                    if (read < 0) break
                    sink.write(buffer, 0, read)
                    total += read
                    // Report at most every quarter megabyte: a progress callback per
                    // 64 KB chunk on a big file is a UI-thread flood, not progress.
                    if (total % (256 * 1024) < 64 * 1024) onProgress?.invoke(total)
                }
                sink.flush()
                total
            }
        }
    }.getOrNull()

    /**
     * A name a provider will accept, or null when there is nothing usable.
     *
     * Path separators and the NUL byte are the two things that turn a rename into a
     * path traversal or a truncated name, and a name of dots is `.` or `..`, which
     * is neither a file nor a folder. Everything else is the user's business.
     */
    fun safeName(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.any { it == '/' || it == '\\' || it == '\u0000' }) return null
        if (trimmed.all { it == '.' }) return null
        if (trimmed.length > 255) return null
        return trimmed
    }

    /** True when the tree has been granted read access right now. */
    fun hasAccess(context: Context, root: Root): Boolean = runCatching {
        val uri = root.toUri() ?: return false
        val granted = context.contentResolver.persistedUriPermissions
        granted.any { it.uri == uri && it.isReadPermission }
    }.getOrDefault(false)

    /** Every tree the OS says OEA currently holds, for a "repair" pass. */
    fun heldTrees(context: Context): List<Uri> = runCatching {
        context.contentResolver.persistedUriPermissions
            .filter { it.isReadPermission }
            .map { it.uri }
    }.getOrDefault(emptyList())
}
