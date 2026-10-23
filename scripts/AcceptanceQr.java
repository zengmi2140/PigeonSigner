import com.google.zxing.*;
import com.google.zxing.common.HybridBinarizer;
import com.google.zxing.qrcode.QRCodeReader;
import com.google.zxing.qrcode.QRCodeWriter;
import java.awt.image.BufferedImage;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import javax.imageio.ImageIO;

/** Desktop-only rendering of approved public fixtures, with image readback. */
public class AcceptanceQr {
    public static void main(String[] args) throws Exception {
        Path output = Path.of(args[1]);
        int count = 0;
        for (String line : Files.readAllLines(Path.of(args[0]))) {
            String[] fields = line.split("\t");
            byte[] bytes = HexFormat.of().parseHex(fields[1]);
            var matrix = new QRCodeWriter().encode(new String(bytes, StandardCharsets.ISO_8859_1),
                BarcodeFormat.QR_CODE, 0, 0,
                Map.of(EncodeHintType.CHARACTER_SET, "ISO-8859-1", EncodeHintType.MARGIN, 4));
            int scale = Math.max(1, 720 / matrix.getWidth());
            int side = matrix.getWidth() * scale;
            var image = new BufferedImage(side, side, BufferedImage.TYPE_INT_RGB);
            for (int y = 0; y < side; y++) for (int x = 0; x < side; x++)
                image.setRGB(x, y, matrix.get(x / scale, y / scale) ? 0 : 0xffffff);
            Path path = output.resolve(fields[0] + ".png");
            Files.createDirectories(path.getParent());
            ImageIO.write(image, "PNG", path.toFile());
            BufferedImage saved = ImageIO.read(path.toFile());
            LuminanceSource source = new LuminanceSource(side, side) {
                public byte[] getRow(int y, byte[] row) {
                    if (row == null || row.length < side) row = new byte[side];
                    for (int x = 0; x < side; x++) row[x] = (byte)(saved.getRGB(x, y) & 255);
                    return row;
                }
                public byte[] getMatrix() {
                    byte[] all = new byte[side * side];
                    for (int y = 0; y < side; y++) System.arraycopy(getRow(y, null), 0, all, y * side, side);
                    return all;
                }
            };
            Result decoded = new QRCodeReader().decode(new BinaryBitmap(new HybridBinarizer(source)),
                Map.of(DecodeHintType.CHARACTER_SET, "ISO-8859-1"));
            if (!Arrays.equals(bytes, decoded.getText().getBytes(StandardCharsets.ISO_8859_1)))
                throw new IllegalStateException("QR image readback mismatch: " + fields[0]);
            count++;
        }
        System.out.println("PASS: " + count + " public fixture PNGs, integer modules, four-module margins and exact image readback");
    }
}
