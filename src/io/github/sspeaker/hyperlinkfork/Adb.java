package io.github.sspeaker.hyperlinkfork;

import android.annotation.TargetApi;
import android.net.ssl.SSLSockets;
import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPublicKey;
import java.util.Arrays;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509TrustManager;

/**
 * A small adb client for this phone's own Wireless debugging. It never talks to another device.
 * Formats: packages/modules/adb in AOSP (pairing_connection.cpp, pairing_auth.cpp, protocol.txt).
 */
@TargetApi(Build.VERSION_CODES.BAKLAVA) // exportKeyingMaterial
final class Adb {
    private static final String KEY = "adb", NAME = "HyperLinkFork";
    private static final int TIMEOUT = 15000, PEER_INFO = 8192;
    private static final int CNXN = 0x4e584e43, STLS = 0x534c5453, OPEN = 0x4e45504f, OKAY = 0x59414b4f, WRTE = 0x45545257, CLSE = 0x45534c43;

    private Adb() {}

    /** The six-digit code did not match. */
    static final class WrongCode extends IOException { WrongCode(Throwable cause) { super("wrong pairing code", cause); } }

    static void pair(int port, String code) throws IOException, GeneralSecurityException {
        KeyStore.PrivateKeyEntry key = key();
        try (SSLSocket tls = secure(connect(port), port, key)) {
            byte[] exported = SSLSockets.exportKeyingMaterial(tls, "adb-label\0", null, 64);
            if (exported == null) throw new IOException("no keying material");
            byte[] password = ByteBuffer.allocate(code.length() + 64).put(ascii(code)).put(exported).array();
            Spake2 spake = new Spake2(ascii("adb pair client\0"), ascii("adb pair server\0"), password);
            DataInputStream in = new DataInputStream(tls.getInputStream());
            send(tls.getOutputStream(), 0, spake.message);
            byte[] theirs = receive(in, 0);
            try {
                SecretKeySpec secret = new SecretKeySpec(hkdf(spake.key(theirs)), "AES");
                byte[] info = ByteBuffer.allocate(PEER_INFO).put((byte) 0) // type 0: an adb public key
                        .put(Base64.getEncoder().encode(publicKey((RSAPublicKey) key.getCertificate().getPublicKey()))).put(ascii(" " + NAME + "\0")).array();
                send(tls.getOutputStream(), 1, crypt(Cipher.ENCRYPT_MODE, secret, info));
                crypt(Cipher.DECRYPT_MODE, secret, receive(in, 1));
            } catch (IOException | GeneralSecurityException e) { throw new WrongCode(e); }
        }
    }

    /** Runs one command with the rights of adb and returns what it printed. */
    static String shell(int port, String command) throws IOException, GeneralSecurityException { return service(port, "shell:" + command); }

    static String service(int port, String service) throws IOException, GeneralSecurityException {
        try (Socket plain = connect(port)) {
            write(plain.getOutputStream(), CNXN, 0x01000001, 256 * 1024, ascii("host::features=\0"));
            if (read(new DataInputStream(plain.getInputStream())).command != STLS) throw new IOException("no TLS offered");
            write(plain.getOutputStream(), STLS, 0x01000000, 0, new byte[0]);
            try (SSLSocket tls = secure(plain, port, key())) {
                DataInputStream in = new DataInputStream(tls.getInputStream());
                OutputStream out = tls.getOutputStream();
                if (read(in).command != CNXN) throw new IOException("not connected");
                write(out, OPEN, 1, 0, ascii(service + "\0"));
                ByteArrayOutputStream text = new ByteArrayOutputStream();
                while (true) {
                    Packet p = read(in);
                    if (p.command == WRTE) { text.write(p.data); write(out, OKAY, 1, p.arg0, new byte[0]); }
                    else if (p.command == CLSE) return text.toString(StandardCharsets.UTF_8).trim();
                }
            }
        }
    }

    /** Our identity. The private key stays in the Android Keystore, where not even this app can read it. */
    private static KeyStore.PrivateKeyEntry key() throws IOException, GeneralSecurityException {
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (!store.containsAlias(KEY)) {
            KeyPairGenerator generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore");
            // TLS prepares the padding itself and needs the plain RSA operation.
            generator.initialize(new KeyGenParameterSpec.Builder(KEY, KeyProperties.PURPOSE_SIGN | KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setKeySize(2048).setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
                    .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1, KeyProperties.SIGNATURE_PADDING_RSA_PSS)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setRandomizedEncryptionRequired(false).build());
            generator.generateKeyPair();
        }
        return (KeyStore.PrivateKeyEntry) store.getEntry(KEY, null);
    }

    private static Socket connect(int port) throws IOException {
        Socket s = new Socket();
        s.connect(new InetSocketAddress("127.0.0.1", port), 3000);
        s.setSoTimeout(TIMEOUT);
        s.setTcpNoDelay(true);
        return s;
    }

    private static SSLSocket secure(Socket plain, int port, KeyStore.PrivateKeyEntry key) throws IOException, GeneralSecurityException {
        SSLContext context = SSLContext.getInstance("TLSv1.3");
        context.init(new KeyManager[] {new Identity(key)}, new TrustManager[] {new AnyServer()}, null);
        SSLSocket tls = (SSLSocket) context.getSocketFactory().createSocket(plain, "127.0.0.1", port, true);
        try { tls.startHandshake(); } catch (IOException e) { tls.close(); throw e; }
        return tls;
    }

    // Pairing messages: version, type, length, data.
    private static void send(OutputStream out, int type, byte[] data) throws IOException {
        out.write(ByteBuffer.allocate(6 + data.length).put((byte) 1).put((byte) type).putInt(data.length).put(data).array());
    }

    private static byte[] receive(DataInputStream in, int type) throws IOException {
        int version = in.readByte(), got = in.readByte(), size = in.readInt();
        if (version != 1 || got != type || size <= 0 || size > 2 * PEER_INFO) throw new IOException("bad pairing message");
        byte[] data = new byte[size];
        in.readFully(data);
        return data;
    }

    private static byte[] hkdf(byte[] secret) throws GeneralSecurityException {
        byte[] extracted = hmac(new byte[32], secret);
        return Arrays.copyOf(hmac(extracted, ascii("adb pairing_auth aes-128-gcm key\1")), 16);
    }

    private static byte[] hmac(byte[] key, byte[] data) throws GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        return mac.doFinal(data);
    }

    /** Each side sends one encrypted message, so the counter that makes up the nonce is always zero. */
    private static byte[] crypt(int mode, SecretKeySpec key, byte[] data) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, key, new GCMParameterSpec(128, new byte[12]));
        return cipher.doFinal(data);
    }

    /** The form Android keeps adb keys in: size in words, -1/n mod 2^32, n, 2^4096 mod n, exponent. */
    private static byte[] publicKey(RSAPublicKey key) {
        BigInteger n = key.getModulus(), word = BigInteger.ONE.shiftLeft(32);
        return ByteBuffer.allocate(524).order(ByteOrder.LITTLE_ENDIAN).putInt(64).putInt(word.subtract(n.modInverse(word)).intValue())
                .put(Spake2.littleEndian(n, 256)).put(Spake2.littleEndian(BigInteger.ONE.shiftLeft(4096).mod(n), 256))
                .putInt(key.getPublicExponent().intValue()).array();
    }

    private record Packet(int command, int arg0, byte[] data) {}

    private static void write(OutputStream out, int command, int arg0, int arg1, byte[] data) throws IOException {
        int sum = 0;
        for (byte b : data) sum += b & 0xff;
        out.write(ByteBuffer.allocate(24 + data.length).order(ByteOrder.LITTLE_ENDIAN).putInt(command).putInt(arg0).putInt(arg1)
                .putInt(data.length).putInt(sum).putInt(~command).put(data).array());
    }

    private static Packet read(DataInputStream in) throws IOException {
        byte[] head = new byte[24];
        in.readFully(head);
        ByteBuffer b = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN);
        int command = b.getInt(), arg0 = b.getInt(), size = b.getInt(12);
        if (b.getInt(20) != ~command || size < 0 || size > 1024 * 1024) throw new IOException("bad adb message");
        byte[] data = new byte[size];
        in.readFully(data);
        return new Packet(command, arg0, data);
    }

    private static byte[] ascii(String s) { return s.getBytes(StandardCharsets.US_ASCII); }

    private static final class Identity extends X509ExtendedKeyManager {
        private final KeyStore.PrivateKeyEntry key;
        Identity(KeyStore.PrivateKeyEntry key) { this.key = key; }
        // adb lists the keys it knows in place of certificate issuers, so the usual choice by issuer would find nothing.
        @Override public String chooseClientAlias(String[] types, Principal[] issuers, Socket s) { return KEY; }
        @Override public String[] getClientAliases(String type, Principal[] issuers) { return new String[] {KEY}; }
        @Override public X509Certificate[] getCertificateChain(String alias) { return new X509Certificate[] {(X509Certificate) key.getCertificate()}; }
        @Override public PrivateKey getPrivateKey(String alias) { return key.getPrivateKey(); }
        @Override public String chooseServerAlias(String type, Principal[] issuers, Socket s) { return null; }
        @Override public String[] getServerAliases(String type, Principal[] issuers) { return null; }
    }

    /** adb has no certificate anyone could check: while pairing, the six-digit code proves both sides, and we only ever connect to this phone. */
    private static final class AnyServer implements X509TrustManager {
        @Override public void checkClientTrusted(X509Certificate[] chain, String type) {}
        @Override public void checkServerTrusted(X509Certificate[] chain, String type) {}
        @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
    }
}
