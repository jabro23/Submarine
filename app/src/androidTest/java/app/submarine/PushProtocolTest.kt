package app.submarine

import androidx.test.platform.app.InstrumentationRegistry
import app.submarine.net.Identity
import app.submarine.push.PushSession
import app.submarine.push.PushFirebaseConfig
import app.submarine.push.FirebaseStage
import app.submarine.push.RelayDescriptor
import app.submarine.push.pushRequest
import app.submarine.push.relayTicketFromQr
import app.submarine.push.sprDecode
import app.submarine.push.sprEncode
import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.security.KeyFactory
import java.security.KeyStore
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class PushProtocolTest {
    @Test fun connectionQrAcceptsOnlyTheRelayV2Envelope() {
        assertEquals("{\"test\":true}",relayTicketFromQr("submarine-push-v2:{\"test\":true}"))
        listOf("{\"test\":true}","submarine-push-v1:{}","submarine-push-v2:[]",
            "submarine-push-v2:{"+ "a".repeat(4096)+"}").forEach { payload ->
            assertTrue(runCatching { relayTicketFromQr(payload) }.isFailure)
        }
    }

    @Test fun encryptedControlRequestBindsTheReceiverAndTheProfileSignature() {
        val alias="test-push-${UUID.randomUUID()}"
        try {
            val identity=Identity(alias)
            val relayKey=X25519PrivateKeyParameters(SecureRandom())
            val descriptor=RelayDescriptor(2,"a".repeat(32),"https://demo.firebaseio.com","demo-push","demo-push",
                "app.submarine",sprEncode(relayKey.generatePublicKey().encoded),sprEncode(ByteArray(32)))
            val now=1_000_000L
            val session=PushSession(descriptor,"b".repeat(64),"c".repeat(32),identity.id,"synthetic refresh",now+500_000)
            val body=JSONObject().put("profile",identity.id).put("token","synthetic-test-token")
            val result=pushRequest(session,identity,"register","register",body,now)
            val request=result.payload.getJSONObject("request")
            assertFalse(result.payload.toString().contains("synthetic-test-token"))
            val context=listOf("submarine-push/request/v2",descriptor.relayId,session.device,"register",session.epoch,
                result.id,"register",now,now+120_000L).joinToString("\n")
            val box=request.getString("box")
            val verifier=Signature.getInstance("SHA256withECDSA").apply {
                initVerify(KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(identity.publicKeyBytes)))
                update("$context\n$box".toByteArray())
            }
            assertTrue(verifier.verify(sprDecode(request.getString("sig"))))
            val encrypted=sprDecode(box)
            val shared=ByteArray(32)
            X25519Agreement().apply { init(relayKey); calculateAgreement(X25519PublicKeyParameters(encrypted,0),shared,0) }
            val aes=ByteArray(32)
            HKDFBytesGenerator(SHA256Digest()).apply {
                init(HKDFParameters(shared,null,"submarine-push/token/v2".toByteArray())); generateBytes(aes,0,aes.size)
            }
            val decrypted=Cipher.getInstance("AES/GCM/NoPadding").run {
                init(Cipher.DECRYPT_MODE,SecretKeySpec(aes,"AES"),GCMParameterSpec(128,encrypted.copyOfRange(32,44)))
                updateAAD(context.toByteArray()); doFinal(encrypted,44,encrypted.size-44)
            }
            assertEquals(body.toString(),decrypted.decodeToString())
        } finally {
            KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(alias) }
        }
    }

    @Test fun missingFirebaseConfigurationLeavesPushTurnedOff() {
        val app=InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as SubmarineApp
        org.junit.Assume.assumeTrue(PushFirebaseConfig.forPackage(app.packageName)==null)
        assertFalse(app.pushRelay.supported)
        assertFalse(app.pushRelay.status.value.enabled)
        assertEquals(FirebaseStage.UNCONFIGURED,app.pushRelay.status.value.firebase)
        assertFalse(app.pushRelay.acceptsWake())
    }
}
