import javax.smartcardio.Card;
import javax.smartcardio.CardTerminal;
import javax.smartcardio.CommandAPDU;
import javax.smartcardio.ResponseAPDU;
import javax.smartcardio.TerminalFactory;
import java.util.List;

/** Read-only ACR39U/Satochip applet status probe. Requires JDK 17 and PC/SC. */
public final class InspectSatochipStatus {
    public static void main(String[] args) throws Exception {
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

            ResponseAPDU status = card.getBasicChannel().transmit(
                new CommandAPDU(0xB0, 0x3C, 0x00, 0x00));
            byte[] data = status.getData();
            System.out.printf("GET STATUS SW: %04X; data length: %d%n", status.getSW(), data.length);
            if (status.getSW() != 0x9000 || data.length < 11) return;
            System.out.printf(
                "Protocol: %d.%d; Applet: %d.%d; 2FA: %s; seeded: %s; setup: %s%n",
                data[0] & 255, data[1] & 255, data[2] & 255, data[3] & 255,
                data[8] == 0 ? "off" : "on", data[9] == 0 ? "no" : "yes",
                data[10] == 0 ? "no" : "yes");
        } finally {
            card.disconnect(false);
        }
    }
}
