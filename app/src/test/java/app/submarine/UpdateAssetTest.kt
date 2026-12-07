package app.submarine

import app.submarine.ui.compatibleAsset
import app.submarine.ui.releaseTagVersion
import app.submarine.ui.releaseVersionCode
import org.junit.Assert.*
import org.junit.Test

class UpdateAssetTest {
    @Test fun recognizesPublishedTagSpellingsAndRejectsOtherPaths() {
        assertEquals("0.1.398",releaseTagVersion("v.0.1.398"))
        assertEquals("0.1.404",releaseTagVersion("v0.1.404"))
        assertEquals("0.2.1",releaseTagVersion("v0.2.1"))
        assertEquals("0.3.0",releaseTagVersion("v0.3.0"))
        assertEquals("0.3.1",releaseTagVersion("v0.3.1"))
        assertNull(releaseTagVersion("v0.2.0"))
        assertNull(releaseTagVersion("v0.1.404/extra"))
        assertNull(releaseTagVersion("v0.1.2147483648"))
    }

    @Test fun restartedDisplayNumberKeepsAndroidUpgradeOrder() {
        assertEquals(404,releaseVersionCode("0.1.404"))
        assertEquals(408,releaseVersionCode("0.2.1"))
        assertEquals(409,releaseVersionCode("0.2.2"))
        assertEquals(1407,releaseVersionCode("0.3.0"))
        assertEquals(1408,releaseVersionCode("0.3.1"))
        assertNull(releaseVersionCode("0.2.2147483647"))
        assertNull(releaseVersionCode("0.0.1"))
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
