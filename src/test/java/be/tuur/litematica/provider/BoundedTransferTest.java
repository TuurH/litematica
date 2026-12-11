package be.tuur.litematica.provider;

import java.io.IOException;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class BoundedTransferTest {
    @Test void fragmentedSnapshotRoundTrip() throws IOException {
        byte[] raw = new byte[2_000_000];
        new java.util.Random(42).nextBytes(raw);
        byte[] compressed = BoundedTransfer.compress(raw);
        BoundedTransfer.Assembly assembly = new BoundedTransfer.Assembly();
        int total = (compressed.length + ProviderProtocol.MAX_PART - 1) / ProviderProtocol.MAX_PART;
        byte[] joined = null;
        for (int part = 0; part < total; part++) {
            int from = part * ProviderProtocol.MAX_PART;
            joined = assembly.add(part, total, Arrays.copyOfRange(compressed, from, Math.min(from + ProviderProtocol.MAX_PART, compressed.length)));
            if (part != total - 1) assertNull(joined);
        }
        assertArrayEquals(raw, BoundedTransfer.inflate(joined));
    }
    @Test void rejectsOutOfOrderAndChangingFragmentCounts() throws IOException {
        assertThrows(IOException.class, () -> new BoundedTransfer.Assembly().add(1, 2, new byte[1]));
        BoundedTransfer.Assembly assembly = new BoundedTransfer.Assembly();
        assembly.add(0, 2, new byte[1]);
        assertThrows(IOException.class, () -> assembly.add(1, 3, new byte[1]));
        assertThrows(IOException.class, () -> new BoundedTransfer.Assembly().add(0, 1000000, new byte[1]));
    }
    @Test void rejectsOversizeFragmentsAndInflationBombs() throws IOException {
        assertThrows(IOException.class, () -> new BoundedTransfer.Assembly().add(0, 1, new byte[ProviderProtocol.MAX_PART + 1]));
        var buffer = new java.io.ByteArrayOutputStream();
        try (var gzip = new java.util.zip.GZIPOutputStream(buffer)) { gzip.write(new byte[ProviderProtocol.MAX_INFLATED + 1]); }
        assertThrows(IOException.class, () -> BoundedTransfer.inflate(buffer.toByteArray()));
        assertThrows(IOException.class, () -> BoundedTransfer.inflate(new byte[ProviderProtocol.MAX_SNAPSHOT + 1]));
    }
}
