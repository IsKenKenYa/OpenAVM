package org.openavm.userspace

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GuestKeyMintTest {
    @Test
    fun acceptsOnlySuccessfulLocalSoftwareDevice() {
        val line = "OPENAVM_KEYMINT_V1 software=1 local=1 ping=0 version=5\n"
        val success = GuestOutput(0, line, false)
        assertTrue(localKeyMintSucceeded(success))
        assertFalse(localKeyMintSucceeded(success.copy(exitCode = 1)))
        assertFalse(localKeyMintSucceeded(success.copy(timedOut = true)))
        for (bad in listOf("", line + line, line.replace("local=1", "local=0"), line.replace("ping=0", "ping=-1"),
            line.replace("software=1", "software=0"), line.replace("version=5", "version=6"),
            line.replace(" version=5", ""), line.trimEnd())) {
            assertFalse(localKeyMintSucceeded(success.copy(output = bad, stderr = line)))
        }
    }
}
