// Development-only minimal run check for the pinned Satochip 0.16 / 0.1 applet on
// jCardSim: install, 18-byte SELECT status, INIT_SECURE_CHANNEL with the 0.16 trailer,
// and one wrapped round trip. Independent client crypto is BouncyCastle; no applet code
// is copied. Prints raw APDU traffic for the report and exits non-zero on any mismatch.
import com.licel.jcardsim.base.Simulator;
import com.licel.jcardsim.utils.AIDUtil;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.PrintStream;
import java.math.BigInteger;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import javacard.security.CryptoException;
import javacard.security.KeyBuilder;
import org.bouncycastle.asn1.ASN1Integer;
import org.bouncycastle.asn1.ASN1Sequence;
import org.bouncycastle.asn1.x9.X9ECParameters;
import org.bouncycastle.crypto.digests.SHA1Digest;
import org.bouncycastle.crypto.ec.CustomNamedCurves;
import org.bouncycastle.crypto.engines.AESEngine;
import org.bouncycastle.crypto.macs.HMac;
import org.bouncycastle.crypto.modes.CBCBlockCipher;
import org.bouncycastle.crypto.params.ECDomainParameters;
import org.bouncycastle.crypto.params.ECPublicKeyParameters;
import org.bouncycastle.crypto.params.KeyParameter;
import org.bouncycastle.crypto.params.ParametersWithIV;
import org.bouncycastle.crypto.signers.ECDSASigner;
import org.bouncycastle.math.ec.ECPoint;

public final class SatochipSimCheckV016 {
    private static final X9ECParameters CURVE = CustomNamedCurves.getByName("secp256k1");
    private static final ECDomainParameters DOMAIN =
            new ECDomainParameters(CURVE.getCurve(), CURVE.getG(), CURVE.getN(), CURVE.getH());
    private static final SecureRandom RANDOM = new SecureRandom();
    private static PrintStream out;
    private static Simulator sim;
    private static byte[] macKey;
    private static byte[] aesKey;
    private static int counter = 1;

    public static void main(String[] args) throws Exception {
        out = new PrintStream(new FileOutputStream(FileDescriptor.out), true, "US-ASCII");
        System.setOut(System.err);
        report("transient EC private key (TYPE_EC_FP_PRIVATE_TRANSIENT_DESELECT)", transientEcSupported());

        sim = new Simulator();
        sim.installApplet(AIDUtil.create("5361746F4368697000"),
                Class.forName("org.satochip.applet.Satochip").asSubclass(javacard.framework.Applet.class));
        Class<?> big = Class.forName("org.satochip.applet.Biginteger");
        java.lang.reflect.Field flag = big.getDeclaredField("FLAG_FAST_MULT_VIA_RSA");
        flag.setAccessible(true);
        report("Biginteger RSA multiplication self-test (FLAG_FAST_MULT_VIA_RSA)", flag.getBoolean(null));

        // The project sends the 8-byte "SatoChip" AID; the applet instance AID has a 0x00 suffix.
        byte[] status = expectOk("SELECT", hex("00a40400085361746f43686970"));
        expectEqual("SELECT status", status, hex("001000010000000000000001000000000000"));
        expectEqual("GET_STATUS", expectOk("GET_STATUS", hex("b03c0000")), status);
        expectSw("plain VERIFY_PIN (secure channel required)", hex("b042000004" + "31323334"), 0x9c20);
        expectSw("plain RESET_TO_FACTORY 0xFF (secure channel required)", hex("b0ff0000"), 0x9c20);

        byte[] authentikey = handshake();
        byte[] pin = "1234".getBytes("US-ASCII");
        // args[0]: SETUP APDU captured from the encoder selected by the v0.16 source manifest (PIN 1234, tries 5/1).
        if (args.length != 1) {
            fail("usage: SatochipSimCheckV016 <setup apdu hex from init-vectors.json>");
        }
        expectSecure("SETUP (v0.16 manifest-selected encoder)", hex(args[0]), 0x9000, 0);
        expectEqual("status after SETUP", expectOk("GET_STATUS", hex("b03c0000")),
                hex("001000010501000000000101000000000000"));
        expectSecure("GET_RANDOM before PIN", apdu(0x30, 0x20, 0, new byte[0]), 0x9c06, -1);
        expectSecure("VERIFY_PIN P1=1", apdu(0x42, 1, 0, pin), 0x9c10, -1);
        expectSecure("VERIFY_PIN", apdu(0x42, 0, 0, pin), 0x9000, 0);
        byte[] ad = expectSecure("EXPORT_AUTHENTIKEY 0xAD", apdu(0xad, 0, 0, new byte[0]), 0x9000, -1);
        expectEqual("0xAD x-coordinate equals handshake trailer", Arrays.copyOfRange(ad, 2, 34),
                Arrays.copyOfRange(authentikey, 1, 33));
        verifyDer("0xAD self-signature", authentikey, Arrays.copyOfRange(ad, 0, 34), signatureAt(ad, 34));
        expectSecure("GET_RANDOM 32", apdu(0x30, 0x20, 0, new byte[0]), 0x9000, 32);
        expectSecure("GET_RANDOM P1=0", apdu(0x30, 0, 0, new byte[0]), 0x9c10, -1);
        expectSecure("GET_RANDOM P1=65", apdu(0x30, 65, 0, new byte[0]), 0x9c10, -1);
        expectSecure("deprecated SIGN_TRANSACTION 0x6F", apdu(0x6f, 0, 0, new byte[0]), 0x9c26, -1);
        expectSecure("RESET_TO_FACTORY_V3 wrong P1/P2", apdu(0xfd, 0, 0, new byte[0]), 0x6a86, -1);
        expectSecure("RESET_TO_FACTORY_V3", apdu(0xfd, 0xaa, 0x55, new byte[0]), 0x9000, 0);
        expectEqual("status after reset", expectOk("GET_STATUS", hex("b03c0000")), status);
        out.println("RESULT PASS");
    }

    // Prepare one disposable, seeded applet for Android FFI export checks.
    static Simulator prepareExportCard(String setup, byte[] seed, PrintStream status) throws Exception {
        out = System.err;
        sim = new Simulator();
        sim.installApplet(AIDUtil.create("5361746F4368697000"),
                Class.forName("org.satochip.applet.Satochip").asSubclass(javacard.framework.Applet.class));
        SatochipSimRsaCipher.installIfNeeded();
        expectOk("SELECT", hex("00a40400085361746f43686970"));
        byte[] identity = handshake();
        expectSecure("SETUP", hex(setup), 0x9000, 0);
        expectSecure("VERIFY_PIN", apdu(0x42, 0, 0, hex("31323334")), 0x9000, 0);
        expectSecure("IMPORT_SEED", apdu(0x6c, 64, 0, seed), 0x9000, -1);
        sim.reset();
        status.println("IDENTITY " + hex(identity));
        return sim;
    }

    private static boolean transientEcSupported() {
        try {
            KeyBuilder.buildKey(KeyBuilder.TYPE_EC_FP_PRIVATE_TRANSIENT_DESELECT, KeyBuilder.LENGTH_EC_FP_256, false);
            return true;
        } catch (CryptoException e) {
            return false;
        }
    }

    private static byte[] handshake() throws Exception {
        BigInteger d = new BigInteger(256, RANDOM).mod(DOMAIN.getN().subtract(BigInteger.ONE)).add(BigInteger.ONE);
        byte[] pub = DOMAIN.getG().multiply(d).normalize().getEncoded(false);
        byte[] r = expectOk("INIT_SECURE_CHANNEL", concat(hex("b0810000"), new byte[] {65}, pub));
        int off = 0;
        int xLen = u16(r, off);
        byte[] ephX = Arrays.copyOfRange(r, off + 2, off + 2 + xLen);
        off += 2 + xLen;
        byte[] selfSig = signatureAt(r, off);
        off += 2 + selfSig.length;
        int signedLen = off;
        byte[] akSig = signatureAt(r, off);
        off += 2 + akSig.length;
        int akLen = u16(r, off);
        if (xLen != 32 || akLen != 32 || off + 2 + akLen != r.length) {
            fail("handshake layout: coordx " + xLen + ", trailer " + akLen + ", total " + r.length);
        }
        byte[] akX = Arrays.copyOfRange(r, off + 2, r.length);
        byte[] ephemeral = recover("ephemeral self-signature", ephX, Arrays.copyOfRange(r, 0, 34), selfSig);
        byte[] authentikey = recover("authentikey handshake signature", akX, Arrays.copyOfRange(r, 0, signedLen), akSig);
        out.println("CHECK handshake trailer present: coordx_size=32, ends exactly at response end");
        out.println("INFO authentikey " + hex(authentikey) + " (simulator-generated, test only)");
        ECPoint card = CURVE.getCurve().decodePoint(ephemeral);
        byte[] shared = unsigned32(card.multiply(d).normalize().getAffineXCoord().toBigInteger());
        macKey = hmac(shared, "sc_mac");
        aesKey = Arrays.copyOf(hmac(shared, "sc_key"), 16);
        return authentikey;
    }

    private static byte[] recover(String label, byte[] x, byte[] message, byte[] der) throws Exception {
        for (byte prefix : new byte[] {2, 3}) {
            byte[] candidate = concat(new byte[] {prefix}, x);
            if (verify(candidate, message, der)) {
                out.println("CHECK " + label + " verifies");
                return candidate;
            }
        }
        fail(label + " does not verify for either parity");
        return null;
    }

    private static void verifyDer(String label, byte[] key, byte[] message, byte[] der) throws Exception {
        if (!verify(key, message, der)) {
            fail(label + " does not verify");
        }
        out.println("CHECK " + label + " verifies");
    }

    private static boolean verify(byte[] key, byte[] message, byte[] der) throws Exception {
        ASN1Sequence seq = ASN1Sequence.getInstance(der);
        ECDSASigner signer = new ECDSASigner();
        signer.init(false, new ECPublicKeyParameters(CURVE.getCurve().decodePoint(key), DOMAIN));
        return signer.verifySignature(MessageDigest.getInstance("SHA-256").digest(message),
                ASN1Integer.getInstance(seq.getObjectAt(0)).getValue(),
                ASN1Integer.getInstance(seq.getObjectAt(1)).getValue());
    }

    private static byte[] expectSecure(String label, byte[] plain, int sw, int dataLength) throws Exception {
        byte[] iv = new byte[16];
        RANDOM.nextBytes(iv);
        iv[12] = (byte) (counter >>> 24);
        iv[13] = (byte) (counter >>> 16);
        iv[14] = (byte) (counter >>> 8);
        iv[15] = (byte) counter;
        counter += 2;
        byte[] ct = aes(true, iv, pad(plain));
        byte[] macInput = concat(iv, u16be(ct.length), ct);
        byte[] mac = hmac(macKey, macInput);
        byte[] body = concat(macInput, u16be(20), mac);
        byte[] response = sim.transmitCommand(concat(hex("b0820000"), new byte[] {(byte) body.length}, body));
        int actual = sw(response);
        byte[] data = Arrays.copyOf(response, response.length - 2);
        out.println("APDU " + label + " -> sw " + String.format("%04x", actual) + ", " + data.length + " outer bytes");
        if (actual != sw) {
            fail(label + ": expected sw " + String.format("%04x", sw));
        }
        if (dataLength == 0) {
            if (data.length != 0) {
                fail(label + ": expected no response data (no encrypted envelope)");
            }
            return data;
        }
        if (sw != 0x9000) {
            return data;
        }
        int len = u16(data, 16);
        if (data.length != 18 + len) {
            fail(label + ": response envelope length");
        }
        byte[] plainResponse = unpad(aes(false, Arrays.copyOf(data, 16), Arrays.copyOfRange(data, 18, data.length)));
        if (dataLength > 0 && plainResponse.length != dataLength) {
            fail(label + ": expected " + dataLength + " plaintext bytes, got " + plainResponse.length);
        }
        out.println("CHECK " + label + " plaintext " + plainResponse.length + " bytes (response has no MAC)");
        return plainResponse;
    }

    private static byte[] expectOk(String label, byte[] command) {
        byte[] response = sim.transmitCommand(command);
        out.println("APDU " + label + " " + hex(command) + " -> " + hex(response));
        if (sw(response) != 0x9000) {
            fail(label + ": expected 9000");
        }
        return Arrays.copyOf(response, response.length - 2);
    }

    private static void expectSw(String label, byte[] command, int sw) {
        byte[] response = sim.transmitCommand(command);
        out.println("APDU " + label + " " + hex(command) + " -> " + hex(response));
        if (sw(response) != sw || response.length != 2) {
            fail(label + ": expected " + String.format("%04x", sw));
        }
    }

    private static void expectEqual(String label, byte[] actual, byte[] expected) {
        if (!Arrays.equals(actual, expected)) {
            fail(label + ": " + hex(actual) + " != " + hex(expected));
        }
        out.println("CHECK " + label + " = " + hex(expected));
    }

    private static void report(String label, boolean value) {
        out.println("INFO " + label + ": " + (value ? "available" : "unavailable"));
    }

    private static void fail(String message) {
        out.println("RESULT FAIL " + message);
        System.exit(1);
    }

    private static byte[] apdu(int ins, int p1, int p2, byte[] data) {
        return concat(new byte[] {(byte) 0xb0, (byte) ins, (byte) p1, (byte) p2, (byte) data.length}, data);
    }

    private static byte[] signatureAt(byte[] b, int off) {
        return Arrays.copyOfRange(b, off + 2, off + 2 + u16(b, off));
    }

    private static byte[] hmac(byte[] key, String message) throws Exception {
        return hmac(key, message.getBytes("US-ASCII"));
    }

    private static byte[] hmac(byte[] key, byte[] message) {
        HMac mac = new HMac(new SHA1Digest());
        mac.init(new KeyParameter(key));
        mac.update(message, 0, message.length);
        byte[] result = new byte[20];
        mac.doFinal(result, 0);
        return result;
    }

    private static byte[] aes(boolean encrypt, byte[] iv, byte[] data) {
        CBCBlockCipher cipher = new CBCBlockCipher(new AESEngine());
        cipher.init(encrypt, new ParametersWithIV(new KeyParameter(aesKey), iv));
        byte[] result = new byte[data.length];
        for (int i = 0; i < data.length; i += 16) {
            cipher.processBlock(data, i, result, i);
        }
        return result;
    }

    private static byte[] pad(byte[] data) {
        int n = 16 - data.length % 16;
        byte[] result = Arrays.copyOf(data, data.length + n);
        Arrays.fill(result, data.length, result.length, (byte) n);
        return result;
    }

    private static byte[] unpad(byte[] data) {
        int n = data.length == 0 ? 0 : data[data.length - 1] & 0xff;
        if (n < 1 || n > 16 || n > data.length) {
            fail("invalid response padding");
        }
        return Arrays.copyOf(data, data.length - n);
    }

    private static byte[] unsigned32(BigInteger value) {
        byte[] raw = value.toByteArray();
        byte[] result = new byte[32];
        int n = Math.min(raw.length, 32);
        System.arraycopy(raw, raw.length - n, result, 32 - n, n);
        return result;
    }

    private static int sw(byte[] r) {
        return ((r[r.length - 2] & 0xff) << 8) | (r[r.length - 1] & 0xff);
    }

    private static int u16(byte[] b, int off) {
        return ((b[off] & 0xff) << 8) | (b[off + 1] & 0xff);
    }

    private static byte[] u16be(int v) {
        return new byte[] {(byte) (v >>> 8), (byte) v};
    }

    private static byte[] concat(byte[]... parts) {
        int n = 0;
        for (byte[] p : parts) {
            n += p.length;
        }
        byte[] result = new byte[n];
        int off = 0;
        for (byte[] p : parts) {
            System.arraycopy(p, 0, result, off, p.length);
            off += p.length;
        }
        return result;
    }

    private static byte[] hex(String s) {
        byte[] result = new byte[s.length() / 2];
        for (int i = 0; i < result.length; i++) {
            result[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        }
        return result;
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) {
            sb.append(String.format("%02x", x));
        }
        return sb.toString();
    }
}
