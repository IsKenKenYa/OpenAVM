// SPDX-License-Identifier: AGPL-3.0-only
// Optional host-only companion. No Android classes, guest programs or archive paths are loaded.
import com.google.protobuf.UnknownFieldSet;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipInputStream;

final class Decode {
    private static final int MAX_PACKAGE = 128 * 1024 * 1024;

    private static byte[] member(byte[] archive, String name, int limit) throws IOException {
        try (var zip = new ZipInputStream(new ByteArrayInputStream(archive))) {
            for (var entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                if (entry.getName().equals(name)) {
                    byte[] bytes = zip.readNBytes(limit + 1);
                    if (bytes.length == 0 || bytes.length > limit) throw new IOException(name);
                    return bytes;
                }
            }
        }
        return null;
    }

    // AOSP ApexManifest. Preserve absent flags separately from explicit zero.
    private static String flag(UnknownFieldSet fields, int number) throws IOException {
        if (!fields.hasField(number)) return "absent";
        var values = fields.getField(number).getVarintList();
        if (values.size() != 1 || (values.get(0) != 0 && values.get(0) != 1))
            throw new IOException("invalid manifest boolean");
        return values.get(0) == 1 ? "true" : "false";
    }

    private static String manifest(byte[] archive) throws IOException {
        byte[] bytes = member(archive, "apex_manifest.pb", 65536);
        if (bytes == null) throw new IOException("missing apex_manifest.pb");
        var fields = UnknownFieldSet.parseFrom(bytes);
        var names = fields.getField(1).getLengthDelimitedList();
        var versions = fields.getField(2).getVarintList();
        if (names.size() != 1 || versions.size() != 1) throw new IOException("invalid identity");
        String name = names.get(0).toStringUtf8();
        if (!name.matches("[A-Za-z0-9._-]{1,200}")) throw new IOException("invalid module name");
        return name + "\t" + versions.get(0) + "\t" + flag(fields, 16) + "\t" + flag(fields, 15);
    }

    public static void main(String[] args) throws IOException {
        var input = new DataInputStream(System.in);
        while (true) {
            int high = input.read();
            if (high == -1) return;
            int length = high << 24 | input.readUnsignedByte() << 16 | input.readUnsignedShort();
            if (length <= 0 || length > MAX_PACKAGE) throw new IOException("invalid length");
            byte[] archive = new byte[length];
            input.readFully(archive);
            byte[] inner = member(archive, "original_apex", MAX_PACKAGE);
            String info = manifest(archive);
            if (inner != null && !info.equals(manifest(inner)))
                throw new IOException("outer/inner manifest disagreement");
            int size = inner == null ? 0 : inner.length;
            System.out.write((size + "\t" + info + "\n").getBytes(StandardCharsets.US_ASCII));
            if (inner != null) System.out.write(inner);
            System.out.flush();
            if (System.out.checkError()) throw new IOException("decoder output closed");
        }
    }
}
