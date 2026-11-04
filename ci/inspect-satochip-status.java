import javax.smartcardio.Card;
import javax.smartcardio.CardTerminal;
import javax.smartcardio.CommandAPDU;
import javax.smartcardio.ResponseAPDU;
import javax.smartcardio.TerminalFactory;
import java.util.List;

/** Read-only ACR39U/Satochip applet status probe. Requires JDK 17 and PC/SC. */
public final class InspectSatochipStatus {
    public static void main(String[] args) throws Exception {
        if (args.length == 3 && args[0].equals("--check-status")) {
            byte[] selected = java.util.HexFormat.of().parseHex(args[1]);
            byte[] status = java.util.HexFormat.of().parseHex(args[2]);
            System.out.println(profile(selected, status));
            return;
        }
        if (args.length != 0) throw new IllegalArgumentException("Usage: java ci/inspect-satochip-status.java [--check-status SELECT_HEX STATUS_HEX]");
        List<CardTerminal> terminals = TerminalFactory.getDefault().terminals().list();
        CardTerminal target = null;
        for (CardTerminal terminal : terminals) {
            System.out.println("Reader: " + terminal.getName());
            if (terminal.getName().contains("ACR39U")) target = terminal;
        }
        if (target == null) throw new IllegalStateException("ACR39U not found");
        if (!target.isCardPresent()) throw new IllegalStateException("No card present");

        Card card = target.connect("*");
        try {
            ResponseAPDU select = card.getBasicChannel().transmit(
                new CommandAPDU(0x00, 0xA4, 0x04, 0x00,
                    new byte[] {0x53, 0x61, 0x74, 0x6f, 0x43, 0x68, 0x69, 0x70}));
            System.out.printf("Satochip SELECT SW: %04X%n", select.getSW());
            if (select.getSW() != 0x9000) return;

            byte[] selected = select.getData();
            byte[] data = selected;
            if (selected.length == 0) {
                ResponseAPDU status = card.getBasicChannel().transmit(
                    new CommandAPDU(0xB0, 0x3C, 0x00, 0x00));
                if (status.getSW() != 0x9000) throw new IllegalStateException("GET STATUS failed");
                data = status.getData();
            }
            System.out.printf("Profile: %s; status length: %d%n", profile(selected, data), data.length);
            System.out.printf(
                "Protocol: %d.%d; Applet: %d.%d; 2FA: %s; seeded: %s; setup: %s%n",
                data[0] & 255, data[1] & 255, data[2] & 255, data[3] & 255,
                data[8] == 0 ? "off" : "on", data[9] == 0 ? "no" : "yes",
                data[10] == 0 ? "no" : "yes");
            if (data.length == 18) System.out.printf("NFC policy: %d; random policy: %d%n", data[12] & 255, data[17] & 255);
        } finally {
            card.disconnect(false);
        }
    }
    static String profile(byte[] selected, byte[] data) {
        boolean modern = selected.length != 0;
        int length = modern ? 18 : 12;
        if (data.length != length || (modern && !java.util.Arrays.equals(selected, data))
                || data[0] != 0 || data[1] != (modern ? 16 : 12)
                || data[2] != 0 || data[3] != (modern ? 1 : 5)) {
            throw new IllegalArgumentException("Unsupported Satochip protocol/applet or status length");
        }
        for (int i = 8; i < 12; i++) if ((data[i] & 255) > 1) throw new IllegalArgumentException("Invalid status flag");
        if (modern) {
            if (data[6] != 0 || data[7] != 0 || data[11] != 1
                    || (data[4] & 255) > 16 || (data[5] & 255) > 16) throw new IllegalArgumentException("Invalid 0.16 status");
            for (int i = 12; i < 18; i++) if ((data[i] & 255) > 2) throw new IllegalArgumentException("Invalid policy");
            if (data[10] == 0 && (data[4] != 0 || data[5] != 0 || data[9] != 0)) throw new IllegalArgumentException("Invalid blank status");
        }
        return modern ? "0.16 / 0.1" : "0.12 / 0.5";
    }

}
