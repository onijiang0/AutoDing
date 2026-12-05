package com.hello.kitty.schedule

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import java.security.MessageDigest

/**
 * Signature check for the two cross-process channels between this app and the LSPosed module
 * running inside DingTalk.
 *
 * Both the module (in the DingTalk process) and this app must be signed with the same key for a
 * channel to be trusted. Without this, any installed app could broadcast into DingTalk and forge
 * the coordinates that end up as `input tap` targets.
 */
internal object ChannelTrust {
    private const val TAG = "ChannelTrust"

    /**
     * True when [pkg] is installed and signed with the same certificate as this app.
     * Returns false on any doubt: a missing package, a missing signature or a read failure all
     * mean "do not trust".
     */
    fun sameSignature(context: Context, pkg: String): Boolean {
        if (pkg.isBlank()) return false
        return try {
            val pm = context.packageManager
            val mine = signatureDigest(context, context.packageName) ?: return false
            val theirs = signatureDigest(context, pkg) ?: return false
            mine.contentEquals(theirs)
        } catch (error: Exception) {
            Log.w(TAG, "校验 $pkg 签名失败", error)
            false
        }
    }

    private fun signatureDigest(context: Context, pkg: String): ByteArray? {
        val pm: PackageManager = context.packageManager
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES)
        }
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners
        } else {
            @Suppress("DEPRECATION")
            info.signatures
        } ?: return null
        if (signatures.isEmpty()) return null
        // Use the first signer; multi-signer APKs are not used by this project.
        return MessageDigest.getInstance("SHA-256").digest(signatures[0].toByteArray())
    }
}
