// A fresh, host-only simulator per public fixture. No physical card reader.
import com.licel.jcardsim.base.Simulator;
import java.io.*;
import java.net.*;
import java.util.HexFormat;

public final class AndroidExportCard {
    public static void main(String[] args) throws Exception {
        PrintStream status = System.out;
        System.setOut(System.err);
        BufferedReader input = new BufferedReader(new InputStreamReader(System.in));
        Simulator card = SatochipSimCheckV016.prepareExportCard(
                input.readLine(), HexFormat.of().parseHex(input.readLine()), status);
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            listener.setSoTimeout(60000);
            status.println("PORT " + listener.getLocalPort());
            // One rejected PIN followed by a successful tap.
            for (int tap = 0; tap < 2; tap++) {
                try (Socket socket = listener.accept()) {
                    socket.setSoTimeout(30000);
                    DataInputStream requests = new DataInputStream(socket.getInputStream());
                    DataOutputStream replies = new DataOutputStream(socket.getOutputStream());
                    while (true) {
                        int size;
                        try { size = requests.readUnsignedShort(); } catch (EOFException closed) { break; }
                        byte[] command = new byte[size];
                        requests.readFully(command);
                        byte[] response = card.transmitCommand(command);
                        replies.writeShort(response.length);
                        replies.write(response);
                        replies.flush();
                    }
                }
                card.reset();
            }
        }
    }
}
