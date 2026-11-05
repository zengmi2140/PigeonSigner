// Development-only adapter for the pinned applet's RSA squaring engine.
// BouncyCastle rejects exponent 2 as a public RSA exponent. Its RSAEngine can
// execute the same modular exponentiation using a private-parameter marker.
// The modulus and exponent here are PUBLIC arithmetic constants, never keys.
import java.util.Arrays;
import javacard.security.CryptoException;
import javacard.security.Key;
import javacard.security.RSAPublicKey;
import javacardx.crypto.Cipher;
import org.bouncycastle.crypto.engines.RSAEngine;
import org.bouncycastle.crypto.params.RSAKeyParameters;
import java.math.BigInteger;

public final class SatochipSimRsaCipher extends Cipher {
    private final RSAEngine engine = new RSAEngine();
    private int size;

    public static boolean installIfNeeded() throws Exception {
        Class<?> big = Class.forName("org.satochip.applet.Biginteger");
        java.lang.reflect.Field flag = big.getDeclaredField("FLAG_FAST_MULT_VIA_RSA");
        flag.setAccessible(true);
        if (flag.getBoolean(null)) return false;
        java.lang.reflect.Field key = big.getDeclaredField("rsa_pubkey_pow2");
        key.setAccessible(true);
        SatochipSimRsaCipher adapter = new SatochipSimRsaCipher();
        adapter.init((Key) key.get(null), MODE_ENCRYPT);
        // Independent Java BigInteger oracle for the applet's <=47-byte operands.
        for (int length : new int[]{1, 32, 47}) {
            byte[] input = new byte[96];
            Arrays.fill(input, 96-length, 96, (byte)0xA5);
            byte[] result = new byte[96];
            adapter.doFinal(input, (short)0, (short)96, result, (short)0);
            BigInteger value = new BigInteger(1, input);
            if (!new BigInteger(1,result).equals(value.multiply(value))) throw new AssertionError("RSA square mismatch");
        }
        java.lang.reflect.Field cipher = big.getDeclaredField("rsa_cipher");
        cipher.setAccessible(true);
        cipher.set(null, adapter);
        flag.setBoolean(null, true);
        return true;
    }

    public void init(Key key, byte mode) {
        if (!(key instanceof RSAPublicKey) || mode != MODE_ENCRYPT) CryptoException.throwIt(CryptoException.ILLEGAL_VALUE);
        RSAPublicKey rsa = (RSAPublicKey)key;
        byte[] modulus = new byte[96];
        byte[] exponent = new byte[96];
        int m = rsa.getModulus(modulus, (short)0);
        int e = rsa.getExponent(exponent, (short)0);
        if (m != 96 || e != 1 || exponent[0] != 2) CryptoException.throwIt(CryptoException.ILLEGAL_VALUE);
        size=m;
        engine.init(true, new RSAKeyParameters(true, new BigInteger(1, modulus), BigInteger.valueOf(2)));
    }
    public void init(Key key, byte mode, byte[] bytes, short off, short len) { CryptoException.throwIt(CryptoException.ILLEGAL_VALUE); }
    public byte getCipherAlgorithm() { return CIPHER_RSA; }
    public byte getPaddingAlgorithm() { return PAD_NULL; }
    public byte getAlgorithm() { return ALG_RSA_NOPAD; }
    public short update(byte[] in, short off, short len, byte[] out, short outOff) { CryptoException.throwIt(CryptoException.ILLEGAL_USE); return 0; }
    public short doFinal(byte[] in, short off, short len, byte[] out, short outOff) {
        if (size != 96 || len != size || out.length-outOff<size) CryptoException.throwIt(CryptoException.ILLEGAL_USE);
        byte[] result=engine.processBlock(in,off,len);
        if(result.length>size) CryptoException.throwIt(CryptoException.ILLEGAL_USE);
        Arrays.fill(out,outOff,outOff+size,(byte)0);
        System.arraycopy(result,0,out,outOff+size-result.length,result.length);
        return (short)size;
    }
}
