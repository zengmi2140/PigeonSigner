// Development-only stdin/stdout bridge between Rust tests and a jCardSim-hosted
// SatochipApplet. It ships nothing and contains no applet code.
import com.licel.jcardsim.base.Simulator;
import com.licel.jcardsim.utils.AIDUtil;
import java.io.BufferedReader;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

public final class SatochipSimBridge {
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    public static void main(String[] args) throws Exception {
        PrintStream protocol = new PrintStream(new FileOutputStream(FileDescriptor.out), true, "US-ASCII");
        // Simulator or applet diagnostics must never corrupt the line protocol.
        System.setOut(System.err);
        Simulator simulator = new Simulator();
        // Defaults keep the 0.12 applet; build-v016.sh passes the 0.16 class and instance AID.
        String appletClass = args.length > 0 ? args[0] : "org.satochip.applet.CardEdge";
        String aid = args.length > 1 ? args[1] : "5361746F43686970";
        Class<? extends javacard.framework.Applet> applet =
                Class.forName(appletClass).asSubclass(javacard.framework.Applet.class);
        // The project selects the 8-byte "SatoChip" AID; jCardSim matches longer instance AIDs by prefix.
        simulator.installApplet(AIDUtil.create(aid), applet);
        if (args.length > 0 && appletClass.equals("org.satochip.applet.Satochip")) {
            boolean adapted = SatochipSimRsaCipher.installIfNeeded();
            System.err.println("SIMULATOR RSA squaring adapter: " + adapted);
        }
        BufferedReader input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.US_ASCII));
        protocol.println("READY");
        String line;
        while ((line = input.readLine()) != null) {
            try {
                if (line.startsWith("APDU ")) {
                    protocol.println("OK " + hex(simulator.transmitCommand(bytes(line.substring(5)))));
                } else if (line.equals("RESET")) {
                    simulator.reset();
                    protocol.println("OK");
                } else if (line.equals("QUIT")) {
                    return;
                } else {
                    protocol.println("ERR unknown command");
                }
            } catch (RuntimeException error) {
                protocol.println("ERR " + error.getClass().getSimpleName());
            }
        }
    }

    private static byte[] bytes(String text) {
        if (text.length() % 2 != 0) {
            throw new IllegalArgumentException("odd hex length");
        }
        byte[] out = new byte[text.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(text.substring(2 * i, 2 * i + 2), 16);
        }
        return out;
    }

    private static String hex(byte[] data) {
        char[] out = new char[data.length * 2];
        for (int i = 0; i < data.length; i++) {
            out[2 * i] = HEX[(data[i] >> 4) & 0xF];
            out[2 * i + 1] = HEX[data[i] & 0xF];
        }
        return new String(out);
    }
}
