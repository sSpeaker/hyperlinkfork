package io.github.sspeaker.hyperlinkfork;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;

/**
 * The client side of SPAKE2 on edwards25519 as BoringSSL does it (crypto/curve25519/spake25519.c), which adb uses for pairing.
 * Not constant-time: it runs once per code, against this phone's own adb service.
 */
final class Spake2 {
    private static final BigInteger ONE = BigInteger.ONE, TWO = BigInteger.TWO;
    private static final BigInteger P = ONE.shiftLeft(255).subtract(BigInteger.valueOf(19));
    private static final BigInteger ORDER = ONE.shiftLeft(252).add(new BigInteger("27742317777372353535851937790883648493"));
    private static final BigInteger D = BigInteger.valueOf(-121665).multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P);
    private static final BigInteger SQRT_M1 = TWO.modPow(P.subtract(ONE).shiftRight(2), P);
    private static final BigInteger[] BASE = point("5866666666666666666666666666666666666666666666666666666666666666");
    private static final BigInteger[] M = point("5ada7e4bf6ddd9adb6626d32131c6b5c51a1e347a3478f53cfcf441b88eed12e");
    private static final BigInteger[] N = point("10e3df0ae37d8e7a99b5fe74b44672103dbddcbd06af680d71329a11693bc778");

    private final byte[] myName, theirName, passwordHash;
    private final BigInteger secret, password;
    final byte[] message;

    Spake2(byte[] myName, byte[] theirName, byte[] password) throws GeneralSecurityException {
        this.myName = myName;
        this.theirName = theirName;
        byte[] random = new byte[64];
        new SecureRandom().nextBytes(random);
        secret = number(random).mod(ORDER).shiftLeft(3);
        passwordHash = MessageDigest.getInstance("SHA-512").digest(password);
        // Adding the order until the number divides by eight keeps three bits of the password hash out of the message.
        BigInteger scalar = number(passwordHash).mod(ORDER);
        while (scalar.getLowestSetBit() >= 0 && scalar.getLowestSetBit() < 3) scalar = scalar.add(ORDER.shiftLeft(scalar.getLowestSetBit()));
        this.password = scalar;
        message = bytes(add(multiply(BASE, secret), multiply(M, scalar)));
    }

    byte[] key(byte[] theirMessage) throws GeneralSecurityException, IOException {
        BigInteger[] theirs = theirMessage.length == 32 ? point(theirMessage) : null;
        if (theirs == null) throw new IOException("bad SPAKE2 message");
        BigInteger[] mask = multiply(N, password);
        byte[] shared = bytes(multiply(add(theirs, new BigInteger[] {P.subtract(mask[0]).mod(P), mask[1]}), secret));
        MessageDigest sha = MessageDigest.getInstance("SHA-512");
        for (byte[] part : new byte[][] {myName, theirName, message, theirMessage, shared, passwordHash}) {
            sha.update(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(part.length).array());
            sha.update(part);
        }
        return sha.digest();
    }

    private static BigInteger[] add(BigInteger[] a, BigInteger[] b) {
        BigInteger xx = a[0].multiply(b[0]), yy = a[1].multiply(b[1]), t = xx.mod(P).multiply(yy.mod(P)).mod(P).multiply(D).mod(P);
        // One inversion serves both coordinates.
        BigInteger plus = ONE.add(t), minus = ONE.subtract(t).mod(P), inverse = plus.multiply(minus).modInverse(P);
        return new BigInteger[] {a[0].multiply(b[1]).add(a[1].multiply(b[0])).mod(P).multiply(minus.multiply(inverse).mod(P)).mod(P),
                yy.add(xx).mod(P).multiply(plus.multiply(inverse).mod(P)).mod(P)};
    }

    private static BigInteger[] multiply(BigInteger[] point, BigInteger by) {
        BigInteger[] out = {BigInteger.ZERO, ONE};
        for (int i = by.bitLength() - 1; i >= 0; i--) {
            out = add(out, out);
            if (by.testBit(i)) out = add(out, point);
        }
        return out;
    }

    private static byte[] bytes(BigInteger[] point) {
        return littleEndian(point[0].testBit(0) ? point[1].setBit(255) : point[1], 32);
    }

    private static BigInteger[] point(String hex) { return point(HexFormat.of().parseHex(hex)); }

    /** The point for its 32-byte form, or null if there is none. */
    private static BigInteger[] point(byte[] in) {
        BigInteger n = number(in), y = n.clearBit(255);
        if (y.compareTo(P) >= 0) return null;
        BigInteger yy = y.multiply(y).mod(P), xx = yy.subtract(ONE).multiply(D.multiply(yy).add(ONE).modInverse(P)).mod(P);
        BigInteger x = xx.modPow(P.add(BigInteger.valueOf(3)).shiftRight(3), P);
        if (!x.multiply(x).mod(P).equals(xx)) x = x.multiply(SQRT_M1).mod(P);
        if (!x.multiply(x).mod(P).equals(xx)) return null;
        if (x.testBit(0) != n.testBit(255)) x = P.subtract(x);
        return new BigInteger[] {x, y};
    }

    private static byte[] reverse(byte[] in) {
        byte[] out = new byte[in.length];
        for (int i = 0; i < in.length; i++) out[i] = in[in.length - 1 - i];
        return out;
    }

    /** Little-endian bytes to a number and back. */
    static BigInteger number(byte[] in) { return new BigInteger(1, reverse(in)); }

    static byte[] littleEndian(BigInteger n, int size) {
        byte[] out = new byte[size], in = n.toByteArray();
        for (int i = 0; i < size && i < in.length; i++) out[i] = in[in.length - 1 - i];
        return out;
    }
}
