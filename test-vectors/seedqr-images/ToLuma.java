import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import javax.imageio.ImageIO;

// Converts pinned public SeedQR spec PNGs to raw 8-bit luma, the frame format the app hands to Rust.
// Usage: java ToLuma.java <seedsigner-checkout> <output-dir> (<png-path> <sha256> <name>)...
public class ToLuma {
    public static void main(String[] args) throws Exception {
        Path root = Path.of(args[0]);
        Path out = Path.of(args[1]);
        for (int i = 2; i + 2 < args.length; i += 3) {
            Path png = root.resolve(args[i]);
            byte[] bytes = Files.readAllBytes(png);
            String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            if (!digest.equals(args[i + 1])) throw new IllegalStateException(png + " sha256 " + digest);
            BufferedImage image = ImageIO.read(png.toFile());
            int w = image.getWidth(), h = image.getHeight();
            byte[] luma = new byte[w * h];
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int rgb = image.getRGB(x, y);
                    int r = (rgb >> 16) & 0xff, g = (rgb >> 8) & 0xff, b = rgb & 0xff;
                    // ITU-R BT.601 luma, the same weights as the Android Y plane.
                    luma[y * w + x] = (byte) ((299 * r + 587 * g + 114 * b + 500) / 1000);
                }
            }
            Files.write(out.resolve(args[i + 2] + ".luma"), luma);
            System.out.println(args[i + 2] + " " + w + "x" + h);
        }
    }
}
