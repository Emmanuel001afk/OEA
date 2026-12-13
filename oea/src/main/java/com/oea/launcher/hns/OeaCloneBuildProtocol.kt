package com.oea.launcher.hns

import android.content.Context
import android.os.Bundle
import java.io.File

/** Primitive-only Messenger wire format between Home and the `:clone` heap. */
internal object OeaCloneBuildProtocol {
    const val MSG_BUILD = 1
    const val MSG_SUCCESS = 2
    const val MSG_FAILURE = 3

    private const val RECORD = "record"
    private const val SOURCE_PACKAGE = "sourcePackage"
    private const val CLONE_PACKAGE = "clonePackage"
    private const val SPLITS = "splits"
    private const val NOTES = "notes"
    private const val PRODUCT_NAMES = "productNames"
    private const val PRODUCT_PATHS = "productPaths"
    private const val SIGNER = "signer"
    private const val ERROR_CLASS = "errorClass"
    private const val ERROR_MESSAGE = "errorMessage"
    private const val ERROR_STACK = "errorStack"
    private const val ERROR_OOM = "errorOom"

    fun request(record: OeaHnsStore.CloneRecord): Bundle = Bundle().apply {
        putBundle(RECORD, recordToBundle(record))
    }

    fun record(bundle: Bundle?): OeaHnsStore.CloneRecord {
        requireNotNull(bundle) { "Clone build request had no payload" }
        val data = requireNotNull(bundle.getBundle(RECORD)) { "Clone build request had no clone record" }
        return OeaHnsStore.CloneRecord(
            id = data.requiredString("id"),
            sourcePackage = data.requiredString("sourcePackage"),
            sourceClass = data.getString("sourceClass").orEmpty(),
            label = data.requiredString("label"),
            customLabel = data.getString("customLabel").orEmpty(),
            automaticLabel = data.getBoolean("automaticLabel", true),
            installedPackage = data.getString("installedPackage").orEmpty(),
            showInLauncher = data.getBoolean("showInLauncher"),
            homePinned = data.getBoolean("homePinned"),
            secret = data.getBoolean("secret"),
            importedApkPath = data.getString("importedApkPath").orEmpty(),
            createdAt = data.getLong("createdAt"),
            lastOpenedAt = data.getLong("lastOpenedAt"),
            sourceLastUpdateTime = data.getLong("sourceLastUpdateTime")
        )
    }

    fun success(prepared: OeaHnsCloneInstall.Prepared): Bundle = Bundle().apply {
        putBundle(RECORD, recordToBundle(prepared.record))
        putString(SOURCE_PACKAGE, prepared.report.sourcePackage)
        putString(CLONE_PACKAGE, prepared.report.clonePackage)
        putStringArrayList(SPLITS, ArrayList(prepared.report.splits))
        putStringArrayList(NOTES, ArrayList(prepared.report.notes))
        putStringArrayList(PRODUCT_NAMES, ArrayList(prepared.products.map { it.splitName }))
        putStringArrayList(PRODUCT_PATHS, ArrayList(prepared.products.map { it.file.absolutePath }))
        putString(SIGNER, prepared.signerSha1)
    }

    fun success(context: Context, original: OeaHnsStore.CloneRecord, bundle: Bundle): OeaHnsCloneInstall.Prepared {
        val updated = record(bundle)
        require(cloneRecordUpdateIsValid(original, updated)) {
            "Clone builder changed record fields other than sourceLastUpdateTime"
        }
        val names = bundle.getStringArrayList(PRODUCT_NAMES).orEmpty()
        val paths = bundle.getStringArrayList(PRODUCT_PATHS).orEmpty()
        require(names.isNotEmpty() && names.size == paths.size) { "Clone builder returned incomplete APK products" }
        val root = File(File(context.applicationContext.cacheDir, "hns_clone_work"), original.id).canonicalFile
        val products = names.zip(paths).map { (name, path) ->
            OeaApkCloner.Product(name, validatedProduct(root, path))
        }
        val report = OeaApkCloner.Report(
            sourcePackage = bundle.requiredString(SOURCE_PACKAGE),
            clonePackage = bundle.requiredString(CLONE_PACKAGE),
            splits = bundle.getStringArrayList(SPLITS).orEmpty(),
            notes = bundle.getStringArrayList(NOTES).orEmpty()
        )
        require(report.sourcePackage == original.sourcePackage &&
            report.clonePackage == OeaHnsCloneInstall.clonePackageOf(original)) {
            "Clone builder returned the wrong package identity"
        }
        return OeaHnsCloneInstall.Prepared(
            updated, products, report, bundle.requiredString(SIGNER)
        )
    }

    fun failure(error: Throwable): Bundle {
        val payload = encodeFailure(error)
        return Bundle().apply {
            putString(ERROR_CLASS, payload.className)
            putString(ERROR_MESSAGE, payload.message)
            putBoolean(ERROR_OOM, payload.outOfMemory)
            putString(ERROR_STACK, payload.stack)
        }
    }

    fun failureException(bundle: Bundle): Throwable = decodeFailure(
        bundle.getString(ERROR_CLASS),
        bundle.getString(ERROR_MESSAGE),
        bundle.getBoolean(ERROR_OOM),
        bundle.getString(ERROR_STACK)
    )

    internal data class FailurePayload(
        val className: String,
        val message: String,
        val outOfMemory: Boolean,
        val stack: String
    )

    internal fun encodeFailure(error: Throwable): FailurePayload {
        val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
        seen += error
        var root = error
        while (root.cause != null && root.cause !in seen) {
            root = root.cause!!
            seen += root
        }
        val own = error.message.orEmpty()
        val detail = if (root === error) own else {
            "caused by ${root.javaClass.name}: ${root.message.orEmpty()}" +
                (if (own.isBlank()) "" else " | $own")
        }
        val frames = generateSequence(error) { it.cause }.take(6)
            .flatMap { it.stackTrace.asSequence().take(12) }.take(40)
        return FailurePayload(
            className = error.javaClass.name,
            message = detail.take(2_000),
            outOfMemory = generateSequence(error) { it.cause }.take(6).any { it is OutOfMemoryError },
            stack = frames.joinToString("\n") { frame ->
                "${frame.className}.${frame.methodName}(${frame.fileName}:${frame.lineNumber})"
            }
        )
    }

    internal fun decodeFailure(
        rawClassName: String?,
        rawMessage: String?,
        outOfMemory: Boolean,
        rawStack: String?
    ): Throwable {
        val className = rawClassName.orEmpty().ifBlank { "CloneBuildException" }
        val detail = rawMessage.orEmpty()
        val message = if (detail.isBlank()) className else "$className: $detail"
        val error = if (outOfMemory) OutOfMemoryError(message) else OeaCloneBuildException(message)
        val remote = rawStack.orEmpty().lineSequence().mapNotNull(::parseFrame).toList()
        if (remote.isNotEmpty()) error.stackTrace = remote.toTypedArray()
        return error
    }

    internal fun validatedProduct(recordRoot: File, path: String): File {
        val file = File(path).canonicalFile
        val buildDir = requireNotNull(file.parentFile) { "Clone builder returned a root-level product" }
        require(
            buildDir.parentFile == recordRoot.canonicalFile &&
                BUILD_DIRECTORY.matches(buildDir.name) && file.isFile && file.length() > 0L
        ) { "Clone builder returned an invalid product path" }
        return file
    }

    internal val BUILD_DIRECTORY = Regex("build-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

    internal fun parseFrame(line: String): StackTraceElement? {
        val open = line.lastIndexOf('(')
        val close = line.lastIndexOf(')')
        if (open <= 0 || close <= open) return null
        val owner = line.substring(0, open)
        val dot = owner.lastIndexOf('.')
        if (dot <= 0) return null
        val location = line.substring(open + 1, close)
        val colon = location.lastIndexOf(':')
        val file = if (colon > 0) location.substring(0, colon).takeUnless { it == "null" } else null
        val number = if (colon > 0) location.substring(colon + 1).toIntOrNull() ?: -1 else -1
        return StackTraceElement(owner.substring(0, dot), owner.substring(dot + 1), file, number)
    }

    private fun recordToBundle(record: OeaHnsStore.CloneRecord): Bundle = Bundle().apply {
        putString("id", record.id)
        putString("sourcePackage", record.sourcePackage)
        putString("sourceClass", record.sourceClass)
        putString("label", record.label)
        putString("customLabel", record.customLabel)
        putBoolean("automaticLabel", record.automaticLabel)
        putString("installedPackage", record.installedPackage)
        putBoolean("showInLauncher", record.showInLauncher)
        putBoolean("homePinned", record.homePinned)
        putBoolean("secret", record.secret)
        putString("importedApkPath", record.importedApkPath)
        putLong("createdAt", record.createdAt)
        putLong("lastOpenedAt", record.lastOpenedAt)
        putLong("sourceLastUpdateTime", record.sourceLastUpdateTime)
    }

    private fun Bundle.requiredString(key: String): String =
        requireNotNull(getString(key)?.takeIf { it.isNotBlank() }) { "Clone build message omitted $key" }
}

internal fun cloneRecordUpdateIsValid(
    original: OeaHnsStore.CloneRecord,
    updated: OeaHnsStore.CloneRecord
): Boolean = updated.copy(sourceLastUpdateTime = original.sourceLastUpdateTime) == original

internal class OeaCloneBuildException(message: String) : Exception(message)
