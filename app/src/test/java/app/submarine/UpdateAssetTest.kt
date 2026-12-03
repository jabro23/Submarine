package app.submarine

import app.submarine.ui.compatibleAsset
import app.submarine.ui.releaseTagVersion
import org.junit.Assert.*
import org.junit.Test

class UpdateAssetTest {
    @Test fun recognizesPublishedTagSpellingsAndRejectsOtherPaths() {
        assertEquals("0.1.398",releaseTagVersion("v.0.1.398"))
        assertEquals("0.1.404",releaseTagVersion("v0.1.404"))
        assertNull(releaseTagVersion("v0.1.404/extra"))
        assertNull(releaseTagVersion("v0.1.2147483648"))
    }

    @Test fun prefersDeviceAbiThenUniversalAndRejectsAnUnrelatedApk() {
        val prefix = "submarine-0.1.377"
        val abis = listOf("arm64-v8a", "armeabi-v7a")
        val arm = "$prefix-arm64-v8a.apk"
        val universal = "$prefix.apk"
        assertEquals(arm, compatibleAsset("0.1.377", setOf(universal, arm), abis))
        assertEquals(universal, compatibleAsset("0.1.377", setOf(universal), abis))
        val namedUniversal = "$prefix-universal.apk"
        assertEquals(namedUniversal, compatibleAsset("0.1.377", setOf(namedUniversal), abis))
        assertEquals(arm, compatibleAsset("0.1.377", setOf(namedUniversal, arm), abis))
        assertNull(compatibleAsset("0.1.377", setOf("$prefix-x86.apk"), abis))
    }
}
