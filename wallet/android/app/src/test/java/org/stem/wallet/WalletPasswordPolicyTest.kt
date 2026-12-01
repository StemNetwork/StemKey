package org.stem.wallet

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WalletPasswordPolicyTest {
    @Test
    fun countsUnicodeCharactersAndCapsTheEncodedLengthOfNewPasswords() {
        assertEquals("Use a password of at least 12 characters", newWalletPasswordProblem("🟦".repeat(6)))
        assertNull(newWalletPasswordProblem("🟦".repeat(12)))
        assertNull(newWalletPasswordProblem("🟦".repeat(256)))
        assertEquals("Choose a shorter password.", newWalletPasswordProblem("🟦".repeat(257)))
    }
}
