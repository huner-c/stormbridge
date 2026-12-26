package com.example.stormbridge

import android.os.Process

/** Pure UID checks for the privileged Shizuku user service. */
object CallerUidPolicy {
    const val OWNER_PACKAGE = "com.example.stormbridge"

    fun sanitizeInitialOwnerUid(candidateUid: Int): Int {
        return if (candidateUid >= Process.FIRST_APPLICATION_UID) candidateUid else -1
    }

    fun isAuthorizedAppCaller(
        callingUid: Int,
        cachedOwnerUid: Int,
        packagesForUid: (Int) -> Array<String>?
    ): Boolean {
        if (callingUid < Process.FIRST_APPLICATION_UID) return false
        if (callingUid == cachedOwnerUid) return true
        return packagesForUid(callingUid)?.any { it == OWNER_PACKAGE } == true
    }

    fun isAuthorizedDestroyCaller(
        callingUid: Int,
        serviceUid: Int,
        isOwnerApp: Boolean
    ): Boolean {
        return isOwnerApp || callingUid == serviceUid || callingUid == Process.ROOT_UID
    }
}
