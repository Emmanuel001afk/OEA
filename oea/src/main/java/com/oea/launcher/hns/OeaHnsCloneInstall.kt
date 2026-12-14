package com.oea.launcher.hns

import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import com.oea.launcher.R
import com.oea.launcher.runtime.OeaRuntime
import java.io.File

/**
 * Builds a real clone and installs it.
 *
 * This is the step the whole feature turns on. Everything before it — the H&S list,
 * the Float and Split buttons, the vault — is bookkeeping until an APK has actually
 * been patched, signed and handed to Android. Until that happens a clone is a row in
 * a list with nothing behind it, which is why [OeaHnsRuntime] shows "not installed"
 * rather than drawing something that is not the app.
 *
 * The work is split in two because it has to be: [gather] reads the source APKs,
 * patches and signs them on a worker thread; [install] writes the result into a
 * `PackageInstaller` session and asks Android to confirm. Android will show its own
 * "install this app?" dialog — that is not optional and OEA cannot suppress it, and
 * pretending otherwise would be a lie about what the phone is doing.
 */
internal object OeaHnsCloneInstall {

    /** Delivered to nobody; see [uninstall]. */
    private const val ACTION_UNINSTALL_RESULT = "com.oea.launcher.hns.UNINSTALL_RESULT"

    /** Everything [install] needs, produced off the main thread by [gather]. */
    class Prepared(
        val record: OeaHnsStore.CloneRecord,
        val products: List<OeaApkCloner.Product>,
        val report: OeaApkCloner.Report,
        val signerSha1: String
    )

    /** A failure with a sentence a person can act on. */
    class Failure(message: String) : Exception(message)

    /**
     * Opens the install flow for [record]. Safe to call from anywhere: the work
     * itself happens in [OeaHnsCloneInstallActivity], off the main thread.
     */
    fun request(
        context: Context,
        record: OeaHnsStore.CloneRecord,
        forceRebuild: Boolean = false,
        remainingRepairIds: ArrayList<String> = arrayListOf()
    ) {
        if (record.sourcePackage == context.packageName ||
            record.sourcePackage.startsWith(OeaAxmlPatcher.CLONE_PACKAGE_ROOT)
        ) {
            android.util.Log.w("OeaHns", "Refused non-original clone source ${record.sourcePackage}")
            return
        }
        val intent = Intent(context.applicationContext, OeaHnsCloneInstallActivity::class.java)
            .putExtra(OeaHnsCloneInstallActivity.EXTRA_CLONE_ID, record.id)
            .putExtra(OeaHnsCloneInstallActivity.EXTRA_FORCE_REBUILD, forceRebuild)
            .putStringArrayListExtra(OeaHnsCloneInstallActivity.EXTRA_REPAIR_QUEUE, remainingRepairIds)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
            .onFailure { android.util.Log.w("OeaHns", "Clone install could not start", it) }
    }

    /** Skips deleted records without reordering or dropping the remaining repair work. */
    internal fun <T> nextRepairRecord(
        queue: List<String>,
        lookup: (String) -> T?
    ): Pair<T, ArrayList<String>>? {
        val remaining = ArrayList<String>()
        val seen = HashSet<String>()
        var first: Pair<T, ArrayList<String>>? = null
        queue.forEach { id ->
            if (!seen.add(id)) return@forEach
            val record = lookup(id) ?: return@forEach
            if (first == null) first = record to remaining else remaining += id
        }
        return first
    }

    /** Sequential repair queue: Android gets one install confirmation at a time. */
    fun requestAll(context: Context, records: List<OeaHnsStore.CloneRecord>) {
        val byId = OeaHnsStore.list(context).associateBy { it.id }
        val (first, queue) = nextRepairRecord(records.map { it.id }) { byId[it] } ?: return
        request(context, first, forceRebuild = true, remainingRepairIds = queue)
    }

    /**
     * Reads, patches and signs. Blocking — call from a worker.
     *
     * The source can be an installed package (base plus its splits) or a standalone
     * `.apk` the user imported, because both end up in the same place: one or more
     * APKs that all declare the same clone package.
     */
    fun gather(
        context: Context,
        record: OeaHnsStore.CloneRecord,
        buildDir: File? = null,
        budget: OeaCloneMemoryBudget.Plan = OeaCloneMemoryBudget.plan(OeaCloneMemoryBudget.runtimeMaxBytes())
    ): Prepared {
        val app = context.applicationContext
        val splits = ArrayList<OeaApkCloner.Split>()

        if (record.importedApkPath.isNotBlank()) {
            val imported = File(record.importedApkPath)
            if (!imported.isFile) throw Failure("The imported .apk is no longer in H&S storage.")
            splits += OeaApkCloner.Split("base.apk", imported)
        } else {
            val info = app.packageManager.getApplicationInfo(record.sourcePackage, 0)
            val base = File(info.sourceDir)
            if (!base.isFile) throw Failure("${record.displayLabel} has no APK on this phone to clone.")
            splits += OeaApkCloner.Split("base.apk", base)
            info.splitSourceDirs?.forEachIndexed { i, dir ->
                val split = File(dir)
                if (split.isFile) {
                    val fileName = split.name.takeIf { it.endsWith(".apk", true) } ?: "split_$i.apk"
                    splits += OeaApkCloner.Split(fileName, split)
                }
            }
        }
        val identity = OeaHnsSigningIdentity.loadOrCreate(File(app.filesDir, "hns_signing"))
        val sourceUpdatedAt = if (record.importedApkPath.isNotBlank()) {
            File(record.importedApkPath).lastModified()
        } else {
            runCatching { app.packageManager.getPackageInfo(record.sourcePackage, 0).lastUpdateTime }
                .getOrDefault(0L)
        }
        // Do not write SharedPreferences here: production gather runs in the
        // isolated :clone process, where Android's preference cache is separate.
        // The updated record travels back in Prepared and Home persists it.
        val updatedRecord = if (sourceUpdatedAt != record.sourceLastUpdateTime) {
            record.copy(sourceLastUpdateTime = sourceUpdatedAt)
        } else record
        // Refuse an entry that cannot fit the builder's heap BEFORE the heap is
        // gone. AEM Store died at 128 MiB with a 56-byte allocation after the
        // graph was already full; the same request can be answered in a
        // sentence, without touching the original app or Home.
        splits.forEach { split ->
            val largest = OeaCloneMemoryBudget.largestEntryBytes(split.file)
            OeaCloneMemoryBudget.refuseIfTooLarge(
                "${record.displayLabel} (${split.name})", largest, budget
            )?.let { throw Failure(it) }
        }
        val workDir = buildDir ?: File(File(app.cacheDir, "hns_clone_work"), record.id)
        OeaApkCloner.cleanUp(workDir)
        val (products, report) = OeaApkCloner.clone(
            splits = splits,
            identity = identity,
            workDir = workDir,
            requestedClonePackage = clonePackageOf(record),
            secret = record.secret,
            budget = budget
        )
        val signed = OeaApkV2Signer.sha1(identity.certificate.encoded)
        return Prepared(updatedRecord, products, report, signed)
    }

    /**
     * Writes [prepared] into a fresh install session and commits it. [result] is the
     * PendingIntent Android reports into; the status arrives as an intent extra.
     */
    /** Deletes only products from that request; a per-build empty directory may go too. */
    fun discardProducts(products: List<OeaApkCloner.Product>) {
        products.forEach { product ->
            runCatching { product.file.delete() }
            val parent = product.file.parentFile
            if (parent != null && parent.name.startsWith("build-")) runCatching { parent.delete() }
        }
    }

    fun install(context: Context, prepared: Prepared, result: PendingIntent): Int {
        val app = context.applicationContext
        val installer = app.packageManager.packageInstaller

        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(prepared.report.clonePackage)
        params.setInstallReason(android.content.pm.PackageManager.INSTALL_REASON_USER)

        val sessionId = try {
            installer.createSession(params)
        } catch (t: Throwable) {
            throw Failure("Android refused to start an install session: ${t.message ?: t.javaClass.simpleName}")
        }

        try {
            installer.openSession(sessionId).use { session ->
                prepared.products.forEach { product ->
                    // Each product is a file on disk, so it goes straight into the
                    // session — no byte array, however large the app.
                    product.file.inputStream().use { stream ->
                        session.openWrite(product.splitName, 0, product.file.length()).use { sink ->
                            stream.copyTo(sink)
                            session.fsync(sink)
                        }
                    }
                }
                session.commit(result.intentSender)
            }
        } catch (t: Throwable) {
            runCatching { installer.abandonSession(sessionId) }
            throw Failure("The install could not be started: ${t.message ?: t.javaClass.simpleName}")
        } finally {
            // The session copied every APK while it was open, so the clones in the
            // cache are only taking space now. A large app leaves ~80 MB here per
            // clone otherwise, and nothing ever came back for it.
            discardProducts(prepared.products)
        }
        return sessionId
    }

    /** The PendingIntent Android delivers the install result to. */
    fun resultIntent(
        context: Context,
        cloneId: String,
        clonePackage: String,
        remainingRepairIds: ArrayList<String> = arrayListOf()
    ): PendingIntent {
        val intent = Intent(context.applicationContext, OeaHnsCloneInstallActivity::class.java)
            .setAction(OeaHnsCloneInstallActivity.ACTION_INSTALL_RESULT)
            .putExtra(OeaHnsCloneInstallActivity.EXTRA_CLONE_ID, cloneId)
            .putExtra(OeaHnsCloneInstallActivity.EXTRA_CLONE_PACKAGE, clonePackage)
            .putStringArrayListExtra(OeaHnsCloneInstallActivity.EXTRA_REPAIR_QUEUE, remainingRepairIds)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        // FLAG_MUTABLE only exists from API 31; below that a PendingIntent is
        // mutable by default, which is what the install status needs it to be.
        val flags = if (Build.VERSION.SDK_INT >= 31) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        return PendingIntent.getActivity(context.applicationContext, cloneId.hashCode(), intent, flags)
    }

    /**
     * Records Android's verified package and applies the real OEA Home placement.
     * Returns false only when a Home tile was requested but could not be placed.
     */
    fun markInstalled(context: Context, cloneId: String, clonePackage: String): Boolean {
        val current = OeaHnsStore.byId(context, cloneId) ?: return false
        require(clonePackage == clonePackageOf(current)) { "Install result package does not belong to this clone" }
        val pinHome = !current.secret && (current.homePinned || OeaHnsStore.autoAddToHome(context))
        // Keep importedApkPath: it is the source needed by Update / repair all.
        // Do not pre-set a new Home flag: setCloneHomePinned must be able to roll
        // placement failure back to the actual pre-install state.
        OeaHnsStore.update(context, current.copy(installedPackage = clonePackage))
        if (!pinHome) return true
        val placed = runCatching { OeaRuntime.engine(context.applicationContext).setCloneHomePinned(cloneId, true) }
            .getOrDefault(false)
        if (!placed) {
            OeaHnsStore.setHomePinnedSilently(context, cloneId, false)
            android.util.Log.w("OeaHns", "Clone installed but OEA Home had no free cell for $cloneId")
        }
        return placed
    }

    /** Stable per-record Android identity; a legacy installed package stays stable across updates. */
    fun clonePackageOf(record: OeaHnsStore.CloneRecord): String =
        record.installedPackage.takeIf {
            it.startsWith(OeaAxmlPatcher.CLONE_PACKAGE_ROOT) && OeaAxmlPatcher.isValidPackageName(it)
        } ?: OeaAxmlPatcher.clonePackageFor(record.sourcePackage, record.id)

    /** Components stay enabled for Android; OeaAppModel filters OEA's own drawer. */
    fun applyLauncherVisibility(context: Context, record: OeaHnsStore.CloneRecord) {
        // Deliberately no setComponentEnabledSetting(DISABLED): disabling LAUNCHER
        // makes a real clone unlaunchable. Secret visibility is a patched category.
    }

    /**
     * True when [packageName] is installed and is a clone OEA built.
     *
     * The name alone is not proof. Nothing but OEA installs into
     * `com.oea.hns.`, but a package there carrying some other key would mean
     * pointing a clone record at an app OEA did not build — and then launching it.
     *
     * There are two proofs that OEA built it, and the second exists because the
     * first one is not durable:
     *
     *  1. **The signature matches OEA's current clone key.** The key lives in
     *     app-private storage, so clearing OEA's data or reinstalling OEA
     *     regenerates it — and every clone ever installed then fails this check,
     *     is treated as a stranger, and gets torn down and rebuilt on every
     *     Float/Split attempt, colliding with itself each time.
     *  2. **The system says OEA's own install session put it there.** The
     *     installer is metadata the system holds, not OEA, so it survives data
     *     clears and reinstalls. A package under the clone root whose install
     *     session OEA created was built and signed by OEA with a key this
     *     install of OEA simply no longer holds. A squatter cannot set this —
     *     the system records who ran the session — so it is provenance, not
     *     trust-by-name, and [reconcileRecord]'s "never launch an app OEA did
     *     not build" invariant still holds.
     */
    fun isOurClone(context: Context, packageName: String): Boolean {
        if (!packageName.startsWith(OeaAxmlPatcher.CLONE_PACKAGE_ROOT)) return false
        val info = runCatching {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNATURES)
        }.getOrNull() ?: return false
        @Suppress("DEPRECATION")
        val signatures = info.signatures ?: return false
        if (signatures.isEmpty()) return false
        val identity = OeaHnsSigningIdentity.loadOrCreate(
            File(context.applicationContext.filesDir, "hns_signing")
        )
        val ours = OeaApkV2Signer.sha1(identity.certificate.encoded)
        if (signatures.any { OeaApkV2Signer.sha1(it.toByteArray()) == ours }) return true
        // Not signed with the key we hold now: either it is a stranger's app on
        // OEA's namespace, or it is OEA's own clone from before the identity
        // changed. The installer says which, and it is the system's answer to
        // give.
        return installedByOea(context, packageName)
    }

    /**
     * True when [packageName] is signed with the key OEA holds now.
     *
     * The key is read, never created. `loadOrCreate` looks harmless in a check and
     * is not: it generates a fresh RSA-2048 key when the stored one cannot be read
     * (a broken file, a cleared data directory, a `filesDir` the caller cannot
     * reach), and from that moment every installed clone — including the one this
     * function is called about, seconds after Android installed and verified it —
     * answers "signed by a different certificate". A check that can silently
     * rotate the signing identity is the one thing it must never do.
     */
    fun hasCurrentSignature(context: Context, packageName: String): Boolean {
        if (!packageName.startsWith(OeaAxmlPatcher.CLONE_PACKAGE_ROOT)) return false
        val info = runCatching {
            if (Build.VERSION.SDK_INT >= 28) {
                context.packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            } else {
                @Suppress("DEPRECATION") context.packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNATURES)
            }
        }.getOrNull() ?: return false
        val signatures = if (Build.VERSION.SDK_INT >= 28) {
            info.signingInfo?.apkContentsSigners ?: info.signingInfo?.signingCertificateHistory
        } else {
            @Suppress("DEPRECATION") info.signatures
        } ?: return false
        val identity = OeaHnsSigningIdentity.existing(
            File(context.applicationContext.filesDir, "hns_signing")
        ) ?: return false
        val ours = OeaApkV2Signer.sha1(identity.certificate.encoded)
        return signatures.any { OeaApkV2Signer.sha1(it.toByteArray()) == ours }
    }

    /**
     * True when the system records OEA's own install session as the installer of
     * [packageName].
     *
     * Read-only package metadata: no permission beyond the query OEA already
     * makes, and nothing on the phone changes.
     */
    private fun installedByOea(context: Context, packageName: String): Boolean {
        val installer = runCatching {
            if (Build.VERSION.SDK_INT >= 30) {
                context.packageManager.getInstallSourceInfo(packageName).installingPackageName
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getInstallerPackageName(packageName)
            }
        }.getOrNull()
        return installer != null && installer == context.packageName
    }

    /**
     * This clone's package when the phone has something installed under its name,
     * whoever signed it.
     *
     * The record is only OEA's memory of an install, and that memory is wrong often
     * enough to matter: removing a clone used to delete the record and leave the
     * installed app behind, and an install whose result never came back left the
     * package on the phone with the record still blank. Either way the next attempt
     * collided with a package OEA had already forgotten — and told the user a clone
     * existed when H&S was showing "Not installed yet" for it.
     */
    fun clonePackageOnPhone(context: Context, record: OeaHnsStore.CloneRecord): String? {
        val pkg = record.installedPackage.ifBlank { clonePackageOf(record) }
        if (!pkg.startsWith(OeaAxmlPatcher.CLONE_PACKAGE_ROOT)) return null
        val present = runCatching {
            context.packageManager.getPackageInfo(pkg, 0)
            true
        }.getOrDefault(false)
        return if (present) pkg else null
    }

    /**
     * A package squatting on this clone's name that OEA did not build.
     *
     * This is what an install conflict actually is: the name is taken, but not
     * by anything OEA installed — a stranger's app wearing a clone's package
     * name, or a copy from an environment where OEA's installer attribution
     * does not apply. OEA's own older clones, signed with an identity OEA no
     * longer holds, answer true in [isOurClone] via their installer and are
     * never reported here. Android will refuse to install over a genuine
     * foreign package, and telling the user to go and uninstall it by hand is
     * one step more than OEA needs when OEA can hand the removal to the system
     * instead.
     */
    fun foreignClonePackage(context: Context, record: OeaHnsStore.CloneRecord): String? {
        val pkg = clonePackageOnPhone(context, record) ?: return null
        // Provenance is enough to launch an older OEA clone, but not to update it
        // in place: Android requires the current signing certificate for that.
        return if (hasCurrentSignature(context, pkg)) null else pkg
    }

    /**
     * What a clone record should say, given what the phone reports.
     *
     * Kept free of Android so the rule itself can be tested. Both directions drift:
     * a clone can be recorded as installed and since removed from Settings, and it
     * can equally be installed while the record still says otherwise. Android is the
     * authority in both cases.
     *
     * [signedByUs] is what stops the second case from trusting a stranger: a package
     * under the clone's name that some other key signed is not this clone, however
     * much its name fits, and marking it installed would make OEA launch an app it
     * did not build.
     */
    internal fun reconcileRecord(
        record: OeaHnsStore.CloneRecord,
        phoneHasClonePackage: Boolean,
        signedByUs: Boolean
    ): OeaHnsStore.CloneRecord {
        if (record.installed) {
            // Recorded as installed. The record is only worth keeping when the phone
            // still has it and it is still ours: a package that is gone, or one that
            // is there under our name but signed by someone else, is not this clone.
            val keep = phoneHasClonePackage && signedByUs
            return if (keep) record else record.copy(installedPackage = "")
        }
        if (!phoneHasClonePackage || !signedByUs) return record
        return record.copy(
            installedPackage = record.installedPackage.ifBlank { clonePackageOf(record) }
        )
    }

    /** Brings a clone record in line with what the phone actually has. */
    fun reconcile(context: Context, record: OeaHnsStore.CloneRecord): OeaHnsStore.CloneRecord {
        val found = clonePackageOnPhone(context, record)
        val ours = found != null && isOurClone(context, found)
        val updated = reconcileRecord(record, found != null, ours)
        if (updated != record) OeaHnsStore.update(context, updated)
        return updated
    }

    /**
     * Removes a clone's package from the phone.
     *
     * Only a name under [OeaAxmlPatcher.CLONE_PACKAGE_ROOT] is ever passed here,
     * and nothing but OEA installs into that root, so this cannot take an app the
     * user installed themselves with it.
     */
    fun uninstall(context: Context, packageName: String, result: PendingIntent? = null) {
        if (!packageName.startsWith(OeaAxmlPatcher.CLONE_PACKAGE_ROOT)) return
        val installer = runCatching { context.packageManager.packageInstaller }.getOrNull() ?: return
        // PackageInstaller.uninstall() refuses a null receiver, and a caller that does
        // not care about the outcome still has to hand it one. A broadcast scoped to
        // OEA's own package, with no receiver registered for it, is delivered to
        // nobody and costs nothing.
        val receiver = result ?: PendingIntent.getBroadcast(
            context.applicationContext,
            packageName.hashCode(),
            Intent(ACTION_UNINSTALL_RESULT).setPackage(context.packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        runCatching { installer.uninstall(packageName, receiver.intentSender) }
            .onFailure {
                android.util.Log.w("OeaHns", "Could not remove $packageName", it)
            }
    }

    /**
     * Request code Android's own uninstall confirmation answers to.
     *
     * Chosen to be unlike anything else this activity asks for, because the result
     * arrives in `onActivityResult` where a collision would be read as some other
     * operation finishing.
     */
    const val REQUEST_SYSTEM_UNINSTALL = 0x5e21

    /**
     * Removes [packageName] by asking the user through Android's own dialog.
     *
     * This is the fallback for the case that made a stale clone unreplaceable.
     * [uninstall] goes through `PackageInstaller.uninstall()`, which Android only
     * honours while OEA is still recorded as the package's installer. That holds
     * right after OEA installs a clone, and stops holding the moment OEA itself is
     * reinstalled — which is precisely when a copy signed by an older key is left
     * behind. The session call then fails, and the clone can never be replaced: the
     * old copy blocks the install and nothing OEA did would clear it.
     *
     * The system dialog does not care who installed what. The user confirms,
     * Android removes the package, and the outcome returns to the activity.
     *
     * Returns false only when the device offers no uninstaller to hand the request
     * to, so the caller can fall back to telling the user where to do it by hand.
     */
    fun uninstallThroughSystem(activity: Activity, packageName: String): Boolean {
        if (!packageName.startsWith(OeaAxmlPatcher.CLONE_PACKAGE_ROOT)) return false
        val request = Intent(Intent.ACTION_DELETE).apply {
            data = Uri.parse("package:$packageName")
            putExtra(Intent.EXTRA_RETURN_RESULT, true)
        }
        return runCatching {
            activity.startActivityForResult(request, REQUEST_SYSTEM_UNINSTALL)
            true
        }.getOrElse {
            android.util.Log.w("OeaHns", "No system uninstaller for $packageName", it)
            false
        }
    }

    /**
     * The result Android reports a stale-package removal into, so the clone can be
     * attempted again once the name is free.
     */
    fun staleRemovalIntent(
        context: Context,
        cloneId: String,
        remainingRepairIds: ArrayList<String> = arrayListOf()
    ): PendingIntent {
        val intent = Intent(context.applicationContext, OeaHnsCloneInstallActivity::class.java)
            .setAction(OeaHnsCloneInstallActivity.ACTION_STALE_REMOVED)
            // Carried so the clone is attempted at most once after a removal: without
            // it, a package Android reports as removed but still has would loop.
            .putExtra(OeaHnsCloneInstallActivity.EXTRA_STALE_REMOVED, true)
            .putExtra(OeaHnsCloneInstallActivity.EXTRA_CLONE_ID, cloneId)
            .putStringArrayListExtra(OeaHnsCloneInstallActivity.EXTRA_REPAIR_QUEUE, remainingRepairIds)
            .putExtra(OeaHnsCloneInstallActivity.EXTRA_FORCE_REBUILD, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val flags = if (Build.VERSION.SDK_INT >= 31) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        return PendingIntent.getActivity(context.applicationContext, cloneId.hashCode(), intent, flags)
    }

    /** Appends Android's own explanation when it gave one. */
    private fun androidSaid(out: StringBuilder, message: String?, legacyStatus: Int) {
        val said = message?.trim().orEmpty()
        if (said.isNotEmpty()) out.append(" Android said: ").append(said).append('.')
        if (legacyStatus != 0) out.append(" (install error ").append(legacyStatus).append(")")
    }

    /**
     * Turns Android's install result into a sentence worth reading.
     *
     * [message] and [legacyStatus] come from the result intent. Android puts the
     * precise reason there — `INSTALL_PARSE_FAILED_RESOURCES_ARSC_COMPRESSED`,
     * `INSTALL_FAILED_NO_MATCHING_ABIS` and so on — and that reason is the only
     * thing that makes a failed clone diagnosable. Guessing at it instead, as this
     * used to, told the user their app "verifies its own signature" when the real
     * problem was the archive OEA had just built.
     */
    fun describeStatus(status: Int, message: String?, legacyStatus: Int = 0): String = when (status) {
        PackageInstaller.STATUS_FAILURE_BLOCKED ->
            "Android blocked the install. Check that OEA is allowed to install apps " +
                "(Settings › Apps › OEA › Install unknown apps), then try again."
        PackageInstaller.STATUS_FAILURE_CONFLICT -> buildString {
            // Android folds seven different failures into this one status --
            // INSTALL_FAILED_ALREADY_EXISTS, _DUPLICATE_PACKAGE, _UPDATE_INCOMPATIBLE,
            // _SHARED_USER_INCOMPATIBLE, _REPLACE_COULDNT_DELETE,
            // _CONFLICTING_PROVIDER and _DUPLICATE_PERMISSION. Picking one and
            // asserting it confidently is how this came to blame a stale clone for
            // what was a redeclared permission. Android's own sentence is the only
            // thing that says which of the seven it actually was.
            append("Android refused this clone because it collides with something already on ")
            append("the phone: a package of the same name, or a permission or provider ")
            append("authority another app already owns.")
            androidSaid(this, message, legacyStatus)
        }
        PackageInstaller.STATUS_FAILURE_INCOMPATIBLE ->
            "This APK cannot run on this phone — its manifest requires something the " +
                "device does not have. The original app has the same limit."
        PackageInstaller.STATUS_FAILURE_INVALID -> buildString {
            append("Android rejected the APK OEA built for this clone.")
            androidSaid(this, message, legacyStatus)
            append(" OEA rebuilds the app's own APK to make it a clone, and this one did " +
                "not survive the rebuild.")
        }
        PackageInstaller.STATUS_FAILURE_STORAGE ->
            "There is not enough storage to install this clone."
        PackageInstaller.STATUS_FAILURE_ABORTED ->
            "The request was cancelled before Android carried it out, so nothing on " +
                "the phone changed."
        // Not a terminal status: it means Android is waiting for the user to answer
        // a system prompt. Callers are expected to launch EXTRA_INTENT and wait —
        // reaching this sentence means that prompt was never shown, and "refused
        // (status -1)" was the misleading word for it.
        PackageInstaller.STATUS_PENDING_USER_ACTION ->
            "Android is waiting for you to confirm this on screen. Check for a system " +
                "dialog and answer it, then try again."
        else -> message?.takeIf { it.isNotBlank() }?.let { "Android said: $it" }
            ?: "Android refused the install (status $status)."
    }

    /**
     * Android's "Install unknown apps" gate for OEA, when this version has one.
     *
     * Declaring `REQUEST_INSTALL_PACKAGES` in the manifest is not the same as the
     * switch being on. If it is off, every install comes back
     * `STATUS_FAILURE_BLOCKED` — and it did so after the whole APK had been
     * patched, signed and handed to a session, which is the slowest possible way
     * to learn a one-tap setting is off. A clone screen reads this before it
     * starts building.
     */
    fun installSourceBlocked(context: Context): Boolean =
        Build.VERSION.SDK_INT >= 26 &&
            !runCatching { context.applicationContext.packageManager.canRequestPackageInstalls() }
                .getOrDefault(true)

    /** Used by the manifest so the install-result activity is a real component. */
    fun title(): String = "Install H&S clone"

    /** Shown in the confirm sheet so the user knows which key signed the clone. */
    fun signingNote(sha1: String): String =
        "Signed with OEA's own key ($sha1). That is why Google's own sign-in button will " +
            "not accept this clone — Google checks the developer's certificate, not OEA's."

    /** The icon the install activity uses. */
    fun icon(): Int = R.drawable.oic_check_circle_fill
}
