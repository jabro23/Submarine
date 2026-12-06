import com.google.crypto.tink.BinaryKeysetReader;
import com.google.crypto.tink.BinaryKeysetWriter;
import com.google.crypto.tink.CleartextKeysetHandle;
import com.google.crypto.tink.HybridDecrypt;
import com.google.crypto.tink.HybridEncrypt;
import com.google.crypto.tink.KeyTemplates;
import com.google.crypto.tink.KeysetHandle;
import com.google.crypto.tink.hybrid.HybridConfig;
import com.google.crypto.tink.proto.Keyset;
import com.google.crypto.tink.proto.OutputPrefixType;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;

public final class RouterBotTinkReference {
    public static void main(String[] args) throws Exception {
        HybridConfig.register();
        Path dir = Path.of(args[1]);
        Path privateKey = dir.resolve("private.bin");
        Path publicKey = dir.resolve("public.bin");
        if (args[0].equals("generate")) {
            KeysetHandle handle = KeysetHandle.generateNew(
                KeyTemplates.get("DHKEM_X25519_HKDF_SHA256_HKDF_SHA256_AES_256_GCM"));
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            CleartextKeysetHandle.write(handle, BinaryKeysetWriter.withOutputStream(out));
            Keyset keys = Keyset.parseFrom(out.toByteArray());
            if (args.length == 3) {
                keys = keys.toBuilder().setKey(0, keys.getKey(0).toBuilder()
                    .setOutputPrefixType(OutputPrefixType.valueOf(args[2]))).build();
            }
            Files.write(privateKey, keys.toByteArray());
            handle = CleartextKeysetHandle.read(BinaryKeysetReader.withBytes(keys.toByteArray()));
            out.reset();
            handle.getPublicKeysetHandle().writeNoSecret(BinaryKeysetWriter.withOutputStream(out));
            Files.write(publicKey, out.toByteArray());
        } else {
            byte[] info = Files.readAllBytes(dir.resolve("info.bin"));
            if (args[0].equals("encrypt")) {
                KeysetHandle handle = KeysetHandle.readNoSecret(
                    BinaryKeysetReader.withBytes(Files.readAllBytes(publicKey)));
                Files.write(dir.resolve("ciphertext.bin"), handle.getPrimitive(HybridEncrypt.class)
                    .encrypt(Files.readAllBytes(dir.resolve("plain.bin")), info));
            } else if (args[0].equals("decrypt")) {
                KeysetHandle handle = CleartextKeysetHandle.read(
                    BinaryKeysetReader.withBytes(Files.readAllBytes(privateKey)));
                Files.write(dir.resolve("plain.bin"), handle.getPrimitive(HybridDecrypt.class)
                    .decrypt(Files.readAllBytes(dir.resolve("ciphertext.bin")), info));
            } else {
                throw new IllegalArgumentException(args[0]);
            }
        }
    }
}
