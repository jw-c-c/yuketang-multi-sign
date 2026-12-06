package cn.yuketang.multisign

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountSessionTest {
    private val loggedIn = Account(
        id = "verified",
        identifier = "test@example.test",
        password = "fixture-password",
        session = Session(cookies = "sessionid=fixture", userId = "fixture-user", savedAt = 10),
        state = SessionState.VALID
    )

    @Test
    fun selectsOnlyEnabledSessionsVerifiedForThisScan() {
        val accounts = listOf(
            loggedIn,
            loggedIn.copy(id = "stale-valid-state"),
            loggedIn.copy(id = "offline", state = SessionState.NETWORK_ERROR),
            loggedIn.copy(id = "disabled", enabled = false),
            loggedIn.copy(id = "signed-out", loginPaused = true),
            loggedIn.copy(id = "no-cookie", session = Session()),
            loggedIn.copy(id = "expired", state = SessionState.INVALID)
        )
        val selected = selectVerifiedAccounts(accounts, accounts.map { it.id }.toSet() - "stale-valid-state")
        assertEquals(listOf("verified"), selected.map { it.id })
    }

    @Test
    fun expiredCookieIsDiscardedButCredentialsRemainForExplicitReauthentication() {
        val expired = loggedIn.clearSession(signedOut = false, message = "expired", checkedAt = 20)
        assertEquals(SessionState.INVALID, expired.state)
        assertFalse(expired.hasUsableSession)
        assertFalse(expired.session.hasSession)
        assertTrue(expired.hasSavedCredentials)
        assertEquals("fixture-user", expired.session.userId)
    }

    @Test
    fun explicitLogoutPausesBatchOperationsWithoutDeletingAccount() {
        val signedOut = loggedIn.clearSession(signedOut = true, message = "done", checkedAt = 20)
        assertEquals(SessionState.SIGNED_OUT, signedOut.state)
        assertFalse(signedOut.participatesInBatch)
        assertFalse(signedOut.session.hasSession)
        assertTrue(signedOut.hasSavedCredentials)
        assertEquals(loggedIn.id, signedOut.id)
    }
}
