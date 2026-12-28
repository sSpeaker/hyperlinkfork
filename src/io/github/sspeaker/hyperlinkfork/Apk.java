package io.github.sspeaker.hyperlinkfork;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Writes the extension: a package with one activity that accepts the given hosts. Android reads links only from a manifest,
 * so new hosts need a package. Plain Java, no Android classes: binary XML manifest, zip, APK Signature Scheme v2.
 */
final class Apk {
    private Apk() {}

    private static final String NS = "http://schemas.android.com/apk/res/android";
    // Attributes the manifest uses. Android looks them up by number and expects every element to list them in this order.
    private static final String[] NAMES = {"theme", "label", "name", "exported", "taskAffinity", "excludeFromRecents", "scheme", "host",
            "minSdkVersion", "versionCode", "versionName", "targetSdkVersion", "allowBackup", "autoVerify"};
    private static final int[] IDS = {0x01010000, 0x01010001, 0x01010003, 0x01010010, 0x01010012, 0x01010017, 0x01010027, 0x01010028,
            0x0101020c, 0x0101021b, 0x0101021c, 0x01010270, 0x01010280, 0x010104ee};
    private static final int REFERENCE = 1, STRING = 3, INT = 0x10, BOOLEAN = 0x12, NO_DISPLAY = 0x01030055;

    static byte[] build(String pkg, String label, int version, Collection<String> hosts, byte[] dex, PrivateKey key, X509Certificate cert)
            throws IOException, GeneralSecurityException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry("AndroidManifest.xml"));
            zip.write(manifest(pkg, label, version, hosts));
            zip.putNextEntry(new ZipEntry("classes.dex"));
            zip.write(dex);
        }
        return sign(out.toByteArray(), key, cert);
    }

    private static byte[] manifest(String pkg, String label, int version, Collection<String> hosts) {
        Xml x = new Xml();
        x.start("manifest", x.number("versionCode", version), x.text("versionName", "" + version), x.plain("package", pkg));
        x.start("uses-sdk", x.number("minSdkVersion", 31), x.number("targetSdkVersion", 36)).end("uses-sdk");
        x.start("application", x.text("label", label), x.flag("allowBackup", false));
        x.start("activity", x.attribute("theme", REFERENCE, NO_DISPLAY), x.text("name", pkg + ".Open"), x.flag("exported", true),
                x.text("taskAffinity", ""), x.flag("excludeFromRecents", true));
        // Without autoVerify adb could not approve the links.
        x.start("intent-filter", x.flag("autoVerify", true));
        x.start("action", x.text("name", "android.intent.action.VIEW")).end("action");
        for (String category : new String[] {"DEFAULT", "BROWSABLE"})
            x.start("category", x.text("name", "android.intent.category." + category)).end("category");
        for (String scheme : new String[] {"http", "https"}) x.start("data", x.text("scheme", scheme)).end("data");
        for (String host : hosts) x.start("data", x.text("host", host)).end("data");
        x.end("intent-filter").end("activity").end("application").end("manifest");
        return x.bytes();
    }

    /** Compiled XML, see ResourceTypes.h in AOSP. */
    private static final class Xml {
        private final List<String> strings = new ArrayList<>(List.of(NAMES)); // the ones with a number have to come first
        private final ByteArrayOutputStream body = new ByteArrayOutputStream();

        private int string(String s) {
            int i = strings.indexOf(s);
            if (i < 0) { i = strings.size(); strings.add(s); }
            return i;
        }

        int[] attribute(String name, int type, int data) { return new int[] {string(NS), string(name), type == STRING ? data : -1, type << 24 | 8, data}; }
        int[] text(String name, String value) { return attribute(name, STRING, string(value)); }
        int[] number(String name, int value) { return attribute(name, INT, value); }
        int[] flag(String name, boolean value) { return attribute(name, BOOLEAN, value ? -1 : 0); }
        int[] plain(String name, String value) { int[] a = text(name, value); a[0] = -1; return a; }

        Xml start(String name, int[]... attributes) {
            ByteBuffer b = node(0x0102, 20 + 20 * attributes.length).putInt(-1).putInt(string(name))
                    .putShort((short) 20).putShort((short) 20).putShort((short) attributes.length).putShort((short) 0).putInt(0);
            for (int[] a : attributes) for (int v : a) b.putInt(v);
            body.writeBytes(b.array());
            return this;
        }

        Xml end(String name) { body.writeBytes(node(0x0103, 8).putInt(-1).putInt(string(name)).array()); return this; }

        private static ByteBuffer node(int type, int size) { return chunk(type, 16, 16 + size).putInt(1).putInt(-1); }

        private static ByteBuffer chunk(int type, int header, int size) { return little(size).putShort((short) type).putShort((short) header).putInt(size); }

        byte[] bytes() {
            int uri = string(NS), prefix = string("android");
            byte[] first = node(0x0100, 8).putInt(prefix).putInt(uri).array(), last = node(0x0101, 8).putInt(prefix).putInt(uri).array();
            ByteArrayOutputStream text = new ByteArrayOutputStream();
            int[] offsets = new int[strings.size()];
            for (int i = 0; i < offsets.length; i++) {
                String s = strings.get(i);
                offsets[i] = text.size();
                text.writeBytes(little(4 + 2 * s.length()).putShort((short) s.length()).put(s.getBytes(StandardCharsets.UTF_16LE)).array());
            }
            while (text.size() % 4 != 0) text.write(0);
            int start = 28 + 4 * offsets.length;
            ByteBuffer pool = chunk(0x0001, 28, start + text.size()).putInt(offsets.length).putInt(0).putInt(0).putInt(start).putInt(0);
            for (int offset : offsets) pool.putInt(offset);
            pool.put(text.toByteArray());
            ByteBuffer ids = chunk(0x0180, 8, 8 + 4 * IDS.length);
            for (int id : IDS) ids.putInt(id);
            byte[] rest = join(pool.array(), ids.array(), first, body.toByteArray(), last);
            return join(chunk(0x0003, 8, 8).putInt(4, 8 + rest.length).array(), rest);
        }
    }

    /** Puts the signature between the files and the directory of the zip. */
    private static byte[] sign(byte[] zip, PrivateKey key, X509Certificate cert) throws GeneralSecurityException {
        ByteBuffer all = ByteBuffer.wrap(zip).order(ByteOrder.LITTLE_ENDIAN);
        int end = zip.length - 22, directory = all.getInt(end + 16); // no zip comment, so the last record has 22 bytes
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        ByteArrayOutputStream chunks = new ByteArrayOutputStream();
        int count = 0;
        for (int[] part : new int[][] {{0, directory}, {directory, end}, {end, zip.length}})
            for (int at = part[0]; at < part[1]; at += 1 << 20, count++) {
                int size = Math.min(1 << 20, part[1] - at);
                sha.update(little(5).put((byte) 0xa5).putInt(size).array());
                sha.update(zip, at, size);
                chunks.writeBytes(sha.digest());
            }
        sha.update(little(5).put((byte) 0x5a).putInt(count).array());
        byte[] algorithm = little(4).putInt(0x0201).array(); // ECDSA with SHA-256
        byte[] signed = join(sized(sized(join(algorithm, sized(sha.digest(chunks.toByteArray()))))), sized(sized(cert.getEncoded())), sized());
        Signature s = Signature.getInstance("SHA256withECDSA");
        s.initSign(key);
        s.update(signed);
        byte[] signer = join(sized(signed), sized(sized(join(algorithm, sized(s.sign())))), sized(cert.getPublicKey().getEncoded()));
        byte[] value = sized(sized(signer));
        long size = 8 + 4 + value.length + 8 + 16;
        byte[] block = little((int) size + 8).putLong(size).putLong(4 + value.length).putInt(0x7109871a).put(value).putLong(size)
                .put("APK Sig Block 42".getBytes(StandardCharsets.US_ASCII)).array();
        all.putInt(end + 16, directory + block.length);
        return ByteBuffer.allocate(zip.length + block.length).put(zip, 0, directory).put(block).put(zip, directory, zip.length - directory).array();
    }

    private static byte[] sized(byte[]... parts) { byte[] data = join(parts); return little(4 + data.length).putInt(data.length).put(data).array(); }

    private static byte[] join(byte[]... parts) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] part : parts) out.writeBytes(part);
        return out.toByteArray();
    }

    private static ByteBuffer little(int size) { return ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN); }
}
