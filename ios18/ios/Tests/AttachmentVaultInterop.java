import com.google.crypto.tink.*;
import com.google.crypto.tink.hybrid.HybridConfig;
import com.google.crypto.tink.proto.Keyset;
import java.io.*;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.security.spec.*;
import java.util.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

public class AttachmentVaultInterop {
    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args[0]);
        byte[] keyset = Files.readAllBytes(dir.resolve("vault-fixture.keyset"));
        byte[] plain = Files.readAllBytes(dir.resolve("vault-fixture.plain"));
        byte[] pub = Files.readAllBytes(dir.resolve("vault-fixture.pub"));
        String name = Files.readString(dir.resolve("vault-fixture.name"));
        if (!Arrays.equals(Keyset.parseFrom(keyset).toByteArray(), keyset)) throw new AssertionError("Noncanonical Tink keyset");
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        String digest = HexFormat.of().formatHex(sha.digest(plain));
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(keyset, "HmacSHA256"));
        String object = HexFormat.of().formatHex(mac.doFinal(("submarine-attachment-archive-v1\n" + digest).getBytes(StandardCharsets.UTF_8)));
        if (!object.equals(name)) throw new AssertionError("Archive object name differs");
        byte[] context = ("submarine-history-v1\n" + HexFormat.of().formatHex(sha.digest(pub)) + "\nattachment-v1:" + name).getBytes(StandardCharsets.UTF_8);
        HybridConfig.register();
        KeysetHandle ks = CleartextKeysetHandle.read(BinaryKeysetReader.withBytes(keyset));
        ByteBuffer swift = ByteBuffer.wrap(Files.readAllBytes(dir.resolve("vault-fixture.swift")));
        byte[] signature = new byte[swift.getInt()]; swift.get(signature);
        byte[] cipher = new byte[swift.remaining()]; swift.get(cipher);
        Signature verifier = Signature.getInstance("SHA256withECDSA");
        verifier.initVerify(KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(pub)));
        verifier.update(context); verifier.update(cipher);
        if (!verifier.verify(signature) || !Arrays.equals(ks.getPrimitive(HybridDecrypt.class).decrypt(cipher,context),plain))
            throw new AssertionError("Android failed to verify or decrypt Swift envelope");
        byte[] androidCipher = ks.getPublicKeysetHandle().getPrimitive(HybridEncrypt.class).encrypt(plain,context);
        AlgorithmParameters params = AlgorithmParameters.getInstance("EC"); params.init(new ECGenParameterSpec("secp256r1"));
        byte[] privateBytes = new byte[32]; Arrays.fill(privateBytes,(byte)1);
        java.security.PrivateKey signing = KeyFactory.getInstance("EC").generatePrivate(new ECPrivateKeySpec(new BigInteger(1,privateBytes),params.getParameterSpec(ECParameterSpec.class)));
        Signature signer = Signature.getInstance("SHA256withECDSA"); signer.initSign(signing); signer.update(context); signer.update(androidCipher);
        byte[] signature2 = signer.sign();
        Files.write(dir.resolve("vault-fixture.java"),ByteBuffer.allocate(4+signature2.length+androidCipher.length).putInt(signature2.length).put(signature2).put(androidCipher).array());
        System.out.println("Android Tink verified canonical private keyset, HMAC name, history signature and HPKE envelope.");
    }
}
