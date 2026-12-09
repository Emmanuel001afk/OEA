package com.oea.launcher.hns

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import com.oea.launcher.R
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

    /** Where the finished clone APKs are staged before the install session reads them. */
    private const val STAGE_DIR = "hns_stage"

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
        thenFloat: Boolean = false
    ) {
        val intent = Intent(context.applicationContext, OeaHnsCloneInstallActivity::class.java)
            .putExtra(OeaHnsCloneInstallActivity.EXTRA_CLONE_ID, record.id)
            .putExtra(OeaHnsCloneInstallActivity.EXTRA_THEN_FLOAT, thenFloat)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
            .onFailure { android.util.Log.w("OeaHns", "Clone install could not start", it) }
    }

    /**
     * Reads, patches and signs. Blocking — call from a worker.
     *
     * The source can be an installed package (base plus its splits) or a standalone
     * `.apk` the user imported, because both end up in the same place: one or more
     * APKs that all declare the same clone package.
     */
    fun gather(context: Context, record: OeaHnsStore.CloneRecord): Prepared {
        val app = context.applicationContext
        val splits = ArrayList<OeaApkCloner.Split>()

        val imported = record.importedApkPath
        if (imported.isNotBlank()) {
            val file = File(imported)
            if (!file.isFile) throw Failure("The imported .apk is no longer in H&S storage.")
            splits += OeaApkCloner.Split("base", file.readBytes())
        } else {
            val info = app.packageManager.getApplicationInfo(record.sourcePackage, 0)
            val base = File(info.sourceDir)
            if (!base.isFile) throw Failure("${record.displayLabel} has no APK on this phone to clone.")
            splits += OeaApkCloner.Split("base", base.readBytes())
            info.splitSourceDirs?.forEachIndexed { i, dir ->
                val split = File(dir)
                if (split.isFile) splits += OeaApkCloner.Split("split$i", split.readBytes())
            }
        }

        val identity = OeaHnsSigningIdentity.loadOrCreate(File(app.filesDir, "hns_signing"))
        val (products, report) = OeaApkCloner.clone(splits, identity)
        val signed = OeaApkV2Signer.sha1(identity.certificate.encoded)
        return Prepared(record, products, report, signed)
    }

    /**
     * Writes [prepared] into a fresh install session and commits it. [result] is the
     * PendingIntent Android reports into; the status arrives as an intent extra.
     */
    fun install(context: Context, prepared: Prepared, result: PendingIntent): Int {
        val app = context.applicationContext
        val installer = app.packageManager.packageInstaller
            ?: throw Failure("This phone has no package installer, so nothing can be installed.")

        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(prepared.report.clonePackage)
        params.setInstallReason(android.content.pm.PackageManager.INSTALL_REASON_USER)

        val stage = File(app.filesDir, STAGE_DIR).apply { mkdirs() }
        val sessionId = try {
            installer.createSession(params)
        } catch (t: Throwable) {
            throw Failure("Android refused to start an install session: ${t.message ?: t.javaClass.simpleName}")
        }

        try {
            installer.openSession(sessionId).use { session ->
                prepared.products.forEachIndexed { index, product ->
                    val staged = File(stage, "clone_${sessionId}_$index.apk")
                    staged.writeBytes(product.apk)
                    staged.inputStream().use { stream ->
                        session.openWrite(product.splitName, 0, staged.length()).use { sink ->
                            stream.copyTo(sink)
                            session.fsync(sink)
                        }
                    }
                    staged.delete()
                }
                session.commit(result.intentSender)
            }
        } catch (t: Throwable) {
            runCatching { installer.abandonSession(sessionId) }
            throw Failure("The install could not be started: ${t.message ?: t.javaClass.simpleName}")
        }
        return sessionId
    }

    /** The PendingIntent Android delivers the install result to. */
    fun resultIntent(
        context: Context,
        cloneId: String,
        clonePackage: String,
        thenFloat: Boolean = false
    ): PendingIntent {
        val intent = Intent(context.applicationContext, OeaHnsCloneInstallActivity::class.java)
            .setAction(OeaHnsCloneInstallActivity.ACTION_INSTALL_RESULT)
            .putExtra(OeaHnsCloneInstallActivity.EXTRA_CLONE_ID, cloneId)
            .putExtra(OeaHnsCloneInstallActivity.EXTRA_CLONE_PACKAGE, clonePackage)
            // The result intent is a different Intent object from the one that
            // started this screen, so the "float it afterwards" instruction has to
            // travel with it or the success handler will not know to.
            .putExtra(OeaHnsCloneInstallActivity.EXTRA_THEN_FLOAT, thenFloat)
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

    /** Records a successful install against the clone, so Float/Split can use it. */
    fun markInstalled(context: Context, cloneId: String, clonePackage: String) {
        val current = OeaHnsStore.byId(context, cloneId) ?: return
        if (current.installedPackage == clonePackage) return
        OeaHnsStore.update(
            context,
            current.copy(installedPackage = clonePackage, importedApkPath = "")
        )
    }

    /** A sentence for the Android status codes a user can actually act on. */
    fun describeStatus(status: Int, message: String?): String = when (status) {
        PackageInstaller.STATUS_FAILURE_BLOCKED ->
            "Android blocked the install. Check that OEA is allowed to install apps " +
                "(Settings › Apps › OEA › Install unknown apps), then try again."
        PackageInstaller.STATUS_FAILURE_CONFLICT ->
            "An app with this clone's package is already installed and was signed differently. " +
                "Uninstall the old clone in Settings › Apps, then clone again."
        PackageInstaller.STATUS_FAILURE_INCOMPATIBLE ->
            "This APK cannot run on this phone — its manifest requires something the " +
                "device does not have. The original app has the same limit."
        PackageInstaller.STATUS_FAILURE_INVALID ->
            "Android rejected the patched APK as invalid. This can happen with apps that " +
                "verify their own signature at install time."
        PackageInstaller.STATUS_FAILURE_STORAGE ->
            "There is not enough storage to install this clone."
        else -> message?.takeIf { it.isNotBlank() }?.let { "Android said: $it" }
            ?: "Android refused the install (status $status)."
    }

    /** Used by the manifest so the install-result activity is a real component. */
    fun title(): String = "Install H&S clone"

    /** Shown in the confirm sheet so the user knows which key signed the clone. */
    fun signingNote(sha1: String): String =
        "Signed with OEA's own key ($sha1). That is why Google's own sign-in button will " +
            "not accept this clone — Google checks the developer's certificate, not OEA's."

    /** The icon the install activity uses. */
    fun icon(): Int = R.drawable.oic_check_circle_fill
}
