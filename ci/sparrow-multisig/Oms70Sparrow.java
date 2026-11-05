import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
public class Oms70Sparrow {
  public static void main(String[] args) throws Exception {
    Class<?> network = Class.forName("com.sparrowwallet.drongo.Network");
    network.getMethod("set", network).invoke(null, network.getField("REGTEST").get(null));
    Class<?> d = Class.forName("com.sparrowwallet.drongo.OutputDescriptor");
    Class<?> purpose = Class.forName("com.sparrowwallet.drongo.KeyPurpose");
    Class<?> wallet = Class.forName("com.sparrowwallet.drongo.wallet.Wallet");
    for (String policy : Files.readAllLines(Path.of(args[0]))) {
      var parsed = d.getMethod("getOutputDescriptor", String.class).invoke(null, policy);
      Object currentWallet = d.getMethod("toWallet").invoke(parsed);
      var exported = d.getMethod("getOutputDescriptor", wallet, List.class, Integer.class)
          .invoke(null, currentWallet, purpose.getField("DEFAULT_PURPOSES").get(null), null);
      System.out.println(d.getMethod("toString", boolean.class).invoke(exported, true));
      Class<?> node = Class.forName("com.sparrowwallet.drongo.wallet.WalletNode");
      for (String name : new String[]{"RECEIVE", "CHANGE"}) {
        var first = wallet.getMethod("getFreshNode", purpose).invoke(currentWallet, purpose.getField(name).get(null));
        System.out.println(node.getMethod("getAddress").invoke(first));
      }
    }
    if (args.length > 1) {
      Class<?> psbt = Class.forName("com.sparrowwallet.drongo.psbt.PSBT");
      var constructor = psbt.getConstructor(byte[].class, boolean.class);
      var verify = psbt.getMethod("verifySignatures");
      for (String encoded : Files.readAllLines(Path.of(args[1]))) {
        var transaction = constructor.newInstance(Base64.getDecoder().decode(encoded), false);
        verify.invoke(transaction);
        System.err.println("PASS Sparrow verified existing partial signatures");
      }
    }
  }
}
