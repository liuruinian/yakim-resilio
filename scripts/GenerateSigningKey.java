import java.security.KeyPairGenerator;
import java.security.KeyFactory;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;

/**
 * 由本地编排脚本捕获输出并直接写入 Kubernetes Secret；不要直接运行或记录输出。
 */
class GenerateSigningKey {
    public static void main(String[] args) throws Exception {
        if (args.length == 1 && (args[0].equals("sign") || args[0].equals("verify"))) {
            var input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
            var decoder = Base64.getDecoder();
            byte[] encodedKey = decoder.decode(input.readLine());
            byte[] content = decoder.decode(input.readLine());
            var signature = Signature.getInstance("Ed25519");
            var factory = KeyFactory.getInstance("Ed25519");
            if (args[0].equals("sign")) {
                signature.initSign(factory.generatePrivate(new PKCS8EncodedKeySpec(encodedKey)));
                signature.update(content);
                System.out.println(Base64.getEncoder().encodeToString(signature.sign()));
            } else {
                signature.initVerify(factory.generatePublic(new X509EncodedKeySpec(encodedKey)));
                signature.update(content);
                System.out.println(signature.verify(decoder.decode(input.readLine())));
            }
            return;
        }
        var key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        System.out.println(Base64.getEncoder().encodeToString(key.getPrivate().getEncoded()));
        System.out.println(Base64.getEncoder().encodeToString(key.getPublic().getEncoded()));
    }
}
