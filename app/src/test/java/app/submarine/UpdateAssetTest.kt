package app.submarine

import app.submarine.ui.compatibleAsset
import org.junit.Assert.*
import org.junit.Test

class UpdateAssetTest {
    @Test fun prefersDeviceAbiThenUniversalAndRejectsAnUnrelatedApk() {
        val prefix = "submarine-0.1.377"
        val abis = listOf("arm64-v8a", "armeabi-v7a")
        val arm = "$prefix-arm64-v8a.apk"
        val universal = "$prefix.apk"
        assertEquals(arm, compatibleAsset("0.1.377", setOf(universal, arm), abis))
        assertEquals(universal, compatibleAsset("0.1.377", setOf(universal), abis))
        assertNull(compatibleAsset("0.1.377", setOf("$prefix-x86.apk"), abis))
    }
}
