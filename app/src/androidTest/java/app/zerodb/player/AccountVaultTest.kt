package app.zerodb.player

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.KeyStore

@RunWith(AndroidJUnit4::class)
class AccountVaultTest {
    @Test fun encryptedValuesSurviveReopenAndRejectTampering() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val slot = "vault-test"
        val file = File(context.noBackupFilesDir, slot)
        val store = AccountVault(context, slot)
        try {
            val value = "synthetic-fixture-only"
            store.write(value)
            val first = file.readBytes()
            assertFalse(first.decodeToString().contains(value))
            assertEquals(value, AccountVault(context, slot).read())
            store.write(value)
            val second = file.readBytes()
            assertFalse(first.contentEquals(second))
            second[second.lastIndex] = (second.last().toInt() xor 1).toByte()
            file.writeBytes(second)
            assertThrows(javax.crypto.AEADBadTagException::class.java) { store.read() }
            store.clear()
            assertNull(store.read())
        } finally {
            store.clear()
            KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry("zerodb.$slot")
        }
    }
}
