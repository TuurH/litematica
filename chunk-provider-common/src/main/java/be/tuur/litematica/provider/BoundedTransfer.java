package be.tuur.litematica.provider;

import java.io.*;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/** Limits both compressed input and expanded data before Minecraft decodes it. */
public final class BoundedTransfer {
    public static byte[] compress(byte[] raw) throws IOException { return compress(raw, 1); }
    public static byte[] compress(byte[] raw, int level) throws IOException {
        if (raw.length > ProviderProtocol.MAX_INFLATED) throw new IOException("Snapshot exceeds expanded size limit");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(out) {{ def.setLevel(Math.clamp(level, 0, 9)); }}) { gzip.write(raw); }
        if (out.size() > ProviderProtocol.MAX_SNAPSHOT) throw new IOException("Snapshot exceeds transfer limit");
        return out.toByteArray();
    }

    public static byte[] inflate(byte[] compressed) throws IOException {
        if (compressed.length > ProviderProtocol.MAX_SNAPSHOT) throw new IOException("Oversize snapshot");
        try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
            byte[] raw = in.readNBytes(ProviderProtocol.MAX_INFLATED + 1);
            if (raw.length > ProviderProtocol.MAX_INFLATED) throw new IOException("Expanded snapshot exceeds limit");
            return raw;
        }
    }

    public static final class Assembly {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();
        private int next;
        private int total = -1;

        public byte[] add(int part, int total, byte[] bytes) throws IOException {
            int maxParts = (ProviderProtocol.MAX_SNAPSHOT + ProviderProtocol.MAX_PART - 1) / ProviderProtocol.MAX_PART;
            if (total < 1 || total > maxParts || part != next || part >= total ||
                (this.total != -1 && total != this.total) || bytes.length < 1 ||
                bytes.length > ProviderProtocol.MAX_PART || out.size() + bytes.length > ProviderProtocol.MAX_SNAPSHOT) {
                throw new IOException("Invalid snapshot fragments");
            }
            this.total = total;
            out.write(bytes);
            return ++next == total ? out.toByteArray() : null;
        }
    }
    private BoundedTransfer() {}
}
