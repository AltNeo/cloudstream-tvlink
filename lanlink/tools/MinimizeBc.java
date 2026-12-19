import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.zip.CRC32;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Java 11 source-file transformer for the pinned private BC closure. */
public final class MinimizeBc {
    private static final String PIN = "12d2d3dd82a9ec15e92ec7c7943ee64f6097c6dc12c07e984f1693b77565b9aa";
    private static final String FINAL_ARTIFACT_OUTPUT_PIN = "aaeadfe345755f01a584a4e750c093d8163da1b4a5b7b182de79f7c2ead1faec";
    private static final String SOURCE = "org/bouncycastle/";
    private static final String PRIVATE = "com/lagradost/cloudstream3/lanlink/internal/bc/";
    private static final Pattern CLASS_REF = Pattern.compile("org/bouncycastle/[A-Za-z0-9_$/]+");
    private static final Pattern PRIVATE_CLASS_REF = Pattern.compile("com/lagradost/cloudstream3/lanlink/internal/bc/[A-Za-z0-9_$/]+");
    private static final Pattern SOURCE_DESCRIPTOR_REF = Pattern.compile("L(org/bouncycastle/[A-Za-z0-9_$/]+)(?=[;<:])");
    private static final Pattern PRIVATE_DESCRIPTOR_REF = Pattern.compile("L(com/lagradost/cloudstream3/lanlink/internal/bc/[A-Za-z0-9_$/]+)(?=[;<:])");
    private static final String[] RAW_X25519_SEEDS = {
        "org/bouncycastle/crypto/digests/SHA256Digest.class",
        "org/bouncycastle/crypto/macs/HMac.class",
        "org/bouncycastle/crypto/modes/ChaCha20Poly1305.class",
        "org/bouncycastle/crypto/params/AEADParameters.class",
        "org/bouncycastle/crypto/params/KeyParameter.class",
        "org/bouncycastle/math/ec/rfc7748/X25519.class"
    };

    public static void main(String[] args) {
        try {
            if (args.length == 3 && "--final-artifact".equals(args[0])) {
                buildFinalArtifact(Path.of(args[1]), Path.of(args[2]));
            }
            else if (args.length == 2 && "--class-references".equals(args[0])) {
                List<String> references = new ArrayList<>(completeClassRefs(Files.readAllBytes(Path.of(args[1]))));
                Collections.sort(references);
                for (String reference : references) System.out.println(reference);
            }
            else if (args.length == 2 && "--verify-closure".equals(args[0])) {
                verifyPrivateClosure(Path.of(args[1]));
                System.out.println("closure-ok");
            }
            else if (args.length == 2 && "--verify-final-artifact".equals(args[0])) verifyFinalArtifact(Path.of(args[1]));
            else { System.err.println("E_BC_USAGE"); System.exit(2); }
        }
        catch (BuildFailure e) { System.err.println(e.code); System.exit(2); }
        catch (Exception e) { System.err.println("E_BC_CLOSURE"); System.exit(2); }
    }

    private static void buildFinalArtifact(Path input, Path output) throws Exception {
        build(input, output, RAW_X25519_SEEDS);
    }

    private static void build(Path input, Path output, String[] seeds) throws Exception {
        String digest = hex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(input)));
        if (!PIN.equals(digest)) throw new BuildFailure("E_BC_HASH");
        Map<String, byte[]> retained = new HashMap<>();
        byte[] license;
        try (JarFile jar = new JarFile(input.toFile())) {
            Set<String> names = new HashSet<>();
            Enumeration<JarEntry> all = jar.entries();
            while (all.hasMoreElements()) names.add(all.nextElement().getName());
            ArrayDeque<String> pending = new ArrayDeque<>();
            Collections.addAll(pending, seeds);
            while (!pending.isEmpty()) {
                String name = pending.removeLast();
                if (retained.containsKey(name)) continue;
                JarEntry entry = jar.getJarEntry(name);
                if (entry == null || !names.contains(name)) throw new BuildFailure("E_BC_CLOSURE");
                byte[] bytes;
                try (DataInputStream stream = new DataInputStream(jar.getInputStream(entry))) {
                    bytes = stream.readAllBytes();
                }
                retained.put(name, bytes);
                Set<String> refs = completeClassRefs(bytes);
                for (String ref : refs) if (ref.startsWith(SOURCE) && !retained.containsKey(ref)) pending.add(ref);
            }
            JarEntry notice = jar.getJarEntry("META-INF/LICENSE.md");
            if (notice == null) throw new BuildFailure("E_BC_CLOSURE");
            try (DataInputStream stream = new DataInputStream(jar.getInputStream(notice))) { license = stream.readAllBytes(); }
        }
        TreeMap<String, byte[]> entries = new TreeMap<>();
        for (Map.Entry<String, byte[]> item : retained.entrySet()) {
            String name = item.getKey();
            entries.put(PRIVATE + name.substring(SOURCE.length()), relocate(item.getValue()));
        }
        entries.put("META-INF/LICENSE.md", license);
        List<String> manifest = new ArrayList<>();
        manifest.add("input=org.bouncycastle:bcprov-jdk18on:1.87");
        manifest.add("input-sha256=" + digest);
        for (String seed : seeds) manifest.add("seed=" + seed);
        manifest.add("retained-class-count=" + retained.size());
        for (String name : entries.keySet()) if (name.endsWith(".class")) manifest.add("class=" + name);
        entries.put("META-INF/TVLINK-BC-MANIFEST.txt", (String.join("\n", manifest) + "\n").getBytes(StandardCharsets.UTF_8));

        Files.createDirectories(output.toAbsolutePath().getParent());
        Files.write(output, storedZip(entries));
    }

    private static void verifyFinalArtifact(Path artifact) throws Exception {
        String digest = hex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(artifact)));
        if (!FINAL_ARTIFACT_OUTPUT_PIN.equals(digest)) throw new BuildFailure("E_BC_ARTIFACT_HASH");
        try (JarFile jar = new JarFile(artifact.toFile())) {
            JarEntry manifestEntry = jar.getJarEntry("META-INF/TVLINK-BC-MANIFEST.txt");
            if (manifestEntry == null || jar.getJarEntry("META-INF/LICENSE.md") == null) {
                throw new BuildFailure("E_BC_ARTIFACT_MANIFEST");
            }
            List<String> manifest;
            try (DataInputStream in = new DataInputStream(jar.getInputStream(manifestEntry))) {
                manifest = List.of(new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\\n"));
            }
            int classStart = 2 + RAW_X25519_SEEDS.length + 1;
            if (manifest.size() < classStart || !manifest.get(0).equals("input=org.bouncycastle:bcprov-jdk18on:1.87")
                || !manifest.get(1).equals("input-sha256=" + PIN)) {
                throw new BuildFailure("E_BC_ARTIFACT_MANIFEST");
            }
            for (int i = 0; i < RAW_X25519_SEEDS.length; i++) {
                if (!manifest.get(2 + i).equals("seed=" + RAW_X25519_SEEDS[i])) throw new BuildFailure("E_BC_ARTIFACT_MANIFEST");
            }
            if (!manifest.get(classStart - 1).equals("retained-class-count=362")) throw new BuildFailure("E_BC_ARTIFACT_MANIFEST");
            List<String> recorded = new ArrayList<>();
            for (int i = classStart; i < manifest.size(); i++) {
                if (!manifest.get(i).startsWith("class=")) throw new BuildFailure("E_BC_ARTIFACT_MANIFEST");
                recorded.add(manifest.get(i).substring("class=".length()));
            }
            List<String> actual = new ArrayList<>();
            Enumeration<JarEntry> entries = jar.entries();
            while (entries.hasMoreElements()) {
                String name = entries.nextElement().getName();
                if (name.startsWith(PRIVATE) && name.endsWith(".class")) actual.add(name);
                if (name.startsWith("org/bouncycastle/") || name.startsWith("META-INF/versions/")
                    || name.startsWith("META-INF/services/")) throw new BuildFailure("E_BC_ARTIFACT_MANIFEST");
            }
            Collections.sort(recorded); Collections.sort(actual);
            if (actual.size() != 362 || !actual.equals(recorded)
                || !actual.contains(PRIVATE + "math/ec/rfc7748/X25519.class")
                || actual.contains(PRIVATE + "crypto/agreement/X25519Agreement.class")) {
                throw new BuildFailure("E_BC_ARTIFACT_MANIFEST");
            }
        }
        verifyPrivateClosure(artifact);
    }

    private static byte[] storedZip(TreeMap<String, byte[]> entries) throws IOException {
        ByteArrayOutputStream archive = new ByteArrayOutputStream();
        List<byte[]> central = new ArrayList<>();
        for (Map.Entry<String, byte[]> item : entries.entrySet()) {
            byte[] name = item.getKey().getBytes(StandardCharsets.UTF_8);
            byte[] data = item.getValue(); CRC32 crc = new CRC32(); crc.update(data);
            long checksum = crc.getValue(); int offset = archive.size();
            littleInt(archive, 0x04034b50); littleShort(archive, 20); littleShort(archive, 0);
            littleShort(archive, 0); littleShort(archive, 0); littleShort(archive, 0x21);
            littleInt(archive, checksum); littleInt(archive, data.length); littleInt(archive, data.length);
            littleShort(archive, name.length); littleShort(archive, 0); archive.write(name); archive.write(data);

            ByteArrayOutputStream record = new ByteArrayOutputStream();
            littleInt(record, 0x02014b50); littleShort(record, 0x0314); littleShort(record, 20);
            littleShort(record, 0); littleShort(record, 0); littleShort(record, 0); littleShort(record, 0x21);
            littleInt(record, checksum); littleInt(record, data.length); littleInt(record, data.length);
            littleShort(record, name.length); littleShort(record, 0); littleShort(record, 0);
            littleShort(record, 0); littleShort(record, 0); littleInt(record, 0x01800000);
            littleInt(record, offset); record.write(name); central.add(record.toByteArray());
        }
        int centralOffset = archive.size();
        for (byte[] record : central) archive.write(record);
        int centralSize = archive.size() - centralOffset;
        littleInt(archive, 0x06054b50); littleShort(archive, 0); littleShort(archive, 0);
        littleShort(archive, entries.size()); littleShort(archive, entries.size());
        littleInt(archive, centralSize); littleInt(archive, centralOffset); littleShort(archive, 0);
        return archive.toByteArray();
    }

    private static void littleShort(ByteArrayOutputStream out, int value) {
        out.write(value & 0xff); out.write((value >>> 8) & 0xff);
    }

    private static void littleInt(ByteArrayOutputStream out, long value) {
        littleShort(out, (int) value); littleShort(out, (int) (value >>> 16));
    }

    private static Set<String> completeClassRefs(byte[] bytes) throws IOException {
        return classFileReferences(bytes, CLASS_REF, SOURCE_DESCRIPTOR_REF);
    }

    private static Set<String> privateClassRefs(byte[] bytes) throws IOException {
        return classFileReferences(bytes, PRIVATE_CLASS_REF, PRIVATE_DESCRIPTOR_REF);
    }

    private static Set<String> classFileReferences(byte[] bytes, Pattern classPattern, Pattern descriptorPattern) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
        if (in.readInt() != 0xCAFEBABE) throw new BuildFailure("E_BC_CLOSURE");
        in.skipBytes(4);
        int count = in.readUnsignedShort();
        String[] utf8 = new String[count];
        int[] classNames = new int[count];
        for (int index = 1; index < count; index++) {
            int tag = in.readUnsignedByte();
            if (tag == 1) utf8[index] = in.readUTF();
            else if (tag == 7) classNames[index] = in.readUnsignedShort();
            else { in.skipBytes(width(tag)); if (tag == 5 || tag == 6) index++; }
        }
        Set<String> refs = new HashSet<>();
        for (int className : classNames) {
            if (className != 0) addReferences(utf8[className], classPattern, descriptorPattern, refs);
        }
        for (String value : utf8) addReferences(value, descriptorPattern, refs);
        return refs;
    }

    private static void addReferences(String value, Pattern pattern, Set<String> refs) {
        if (value == null) return;
        Matcher matcher = pattern.matcher(value);
        while (matcher.find()) refs.add(matcher.group(1) + ".class");
    }

    private static void addReferences(String value, Pattern classPattern, Pattern descriptorPattern, Set<String> refs) {
        if (value == null) return;
        Matcher classMatcher = classPattern.matcher(value);
        while (classMatcher.find()) refs.add(classMatcher.group() + ".class");
        addReferences(value, descriptorPattern, refs);
    }

    private static void verifyPrivateClosure(Path artifact) throws Exception {
        try (JarFile jar = new JarFile(artifact.toFile())) {
            Set<String> available = new HashSet<>();
            Enumeration<JarEntry> entries = jar.entries();
            while (entries.hasMoreElements()) {
                String name = entries.nextElement().getName();
                if (name.startsWith(PRIVATE) && name.endsWith(".class")) available.add(name);
            }
            for (String className : available) {
                JarEntry entry = jar.getJarEntry(className);
                byte[] bytes;
                try (DataInputStream stream = new DataInputStream(jar.getInputStream(entry))) { bytes = stream.readAllBytes(); }
                for (String reference : privateClassRefs(bytes)) {
                    if (!available.contains(reference)) throw new BuildFailure("E_BC_ARTIFACT_DANGLING_TYPE");
                }
            }
        }
    }

    private static byte[] relocate(byte[] bytes) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(bytes.length + 64);
        DataOutputStream out = new DataOutputStream(buffer);
        if (in.readInt() != 0xCAFEBABE) throw new BuildFailure("E_BC_CLOSURE");
        out.writeInt(0xCAFEBABE); out.writeShort(in.readUnsignedShort()); out.writeShort(in.readUnsignedShort());
        int count = in.readUnsignedShort(); out.writeShort(count);
        for (int index = 1; index < count; index++) {
            int tag = in.readUnsignedByte(); out.writeByte(tag);
            if (tag == 1) {
                byte[] value = new byte[in.readUnsignedShort()]; in.readFully(value);
                String text = new String(value, StandardCharsets.ISO_8859_1)
                    .replace("org/bouncycastle/", PRIVATE).replace("org.bouncycastle.", PRIVATE.replace('/', '.'));
                byte[] changed = text.getBytes(StandardCharsets.ISO_8859_1);
                if (changed.length > 65535) throw new BuildFailure("E_BC_CLOSURE");
                out.writeShort(changed.length); out.write(changed);
            } else {
                byte[] value = new byte[width(tag)]; in.readFully(value); out.write(value);
                if (tag == 5 || tag == 6) index++;
            }
        }
        byte[] remainder = in.readAllBytes(); out.write(remainder); out.flush();
        byte[] result = buffer.toByteArray();
        String check = new String(result, StandardCharsets.ISO_8859_1);
        if (check.contains("org/bouncycastle/") || check.contains("org.bouncycastle.")) throw new BuildFailure("E_BC_CLOSURE");
        return result;
    }

    private static int width(int tag) throws IOException {
        switch (tag) {
            case 3: case 4: return 4;
            case 5: case 6: return 8;
            case 7: case 8: case 16: case 19: case 20: return 2;
            case 9: case 10: case 11: case 12: case 17: case 18: return 4;
            case 15: return 3;
            default: throw new BuildFailure("E_BC_CLOSURE");
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder value = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) value.append(String.format("%02x", b & 0xff));
        return value.toString();
    }

    private static final class BuildFailure extends IOException {
        final String code;
        BuildFailure(String code) { this.code = code; }
    }
}
