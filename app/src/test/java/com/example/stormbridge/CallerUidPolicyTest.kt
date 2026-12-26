package com.example.stormbridge

import android.os.Process
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallerUidPolicyTest {
    private val ownerUid = 10234
    private val multiUserOwnerUid = 1010234
    private val foreignUid = 10999

    private fun packagesFor(uid: Int): Array<String>? = when (uid) {
        ownerUid, multiUserOwnerUid -> arrayOf(CallerUidPolicy.OWNER_PACKAGE)
        foreignUid -> arrayOf("com.example.other")
        else -> null
    }

    @Test
    fun sanitizesInitialOwnerUidToAppUidRange() {
        assertEquals(-1, CallerUidPolicy.sanitizeInitialOwnerUid(Process.ROOT_UID))
        assertEquals(-1, CallerUidPolicy.sanitizeInitialOwnerUid(Process.SYSTEM_UID))
        assertEquals(-1, CallerUidPolicy.sanitizeInitialOwnerUid(Process.SHELL_UID))
        assertEquals(ownerUid, CallerUidPolicy.sanitizeInitialOwnerUid(ownerUid))
    }

    @Test
    fun rejectsPrivilegedAndForeignCallersForAppRpcs() {
        assertFalse(CallerUidPolicy.isAuthorizedAppCaller(Process.ROOT_UID, ownerUid, ::packagesFor))
        assertFalse(CallerUidPolicy.isAuthorizedAppCaller(Process.SYSTEM_UID, ownerUid, ::packagesFor))
        assertFalse(CallerUidPolicy.isAuthorizedAppCaller(Process.SHELL_UID, ownerUid, ::packagesFor))
        assertFalse(CallerUidPolicy.isAuthorizedAppCaller(foreignUid, ownerUid, ::packagesFor))
    }

    @Test
    fun allowsOwnerAndMultiUserOwnerPackage() {
        assertTrue(CallerUidPolicy.isAuthorizedAppCaller(ownerUid, ownerUid, ::packagesFor))
        assertTrue(CallerUidPolicy.isAuthorizedAppCaller(ownerUid, -1, ::packagesFor))
        assertTrue(CallerUidPolicy.isAuthorizedAppCaller(multiUserOwnerUid, ownerUid, ::packagesFor))
    }

    @Test
    fun destroyAllowsOwnerServiceUidAndRootOnly() {
        assertTrue(CallerUidPolicy.isAuthorizedDestroyCaller(ownerUid, Process.SHELL_UID, isOwnerApp = true))
        assertTrue(CallerUidPolicy.isAuthorizedDestroyCaller(Process.SHELL_UID, Process.SHELL_UID, isOwnerApp = false))
        assertTrue(CallerUidPolicy.isAuthorizedDestroyCaller(Process.ROOT_UID, Process.SHELL_UID, isOwnerApp = false))
        assertFalse(CallerUidPolicy.isAuthorizedDestroyCaller(foreignUid, Process.SHELL_UID, isOwnerApp = false))
        assertFalse(CallerUidPolicy.isAuthorizedDestroyCaller(Process.SYSTEM_UID, Process.SHELL_UID, isOwnerApp = false))
    }
}
