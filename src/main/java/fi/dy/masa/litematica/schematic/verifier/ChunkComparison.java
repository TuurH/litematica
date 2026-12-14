package fi.dy.masa.litematica.schematic.verifier;

import java.util.*;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import fi.dy.masa.malilib.util.position.IntBoundingBox;

/** Owns section snapshots. No Minecraft world, renderer or item-cache access occurs on workers. */
public record ChunkComparison(Map<BlockState, Integer> correct, Map<BlockState, BlockPos> samples,
                              List<Difference> differences, int schematicBlocks, int clientBlocks, int correctNonAir) {
    public record Difference(long pos, BlockState expected, BlockState found) {}

    public static ChunkComparison compare(LevelChunkSection[] actual, LevelChunkSection[] expected,
                                           List<IntBoundingBox> boxes, int minY, int maxY) {
        var correct = new Object2IntOpenHashMap<BlockState>();
        Map<BlockState, BlockPos> samples = new HashMap<>();
        List<Difference> differences = new ArrayList<>();
        BitSet visited = boxes.size() > 1 ? new BitSet() : null;
        int schematicBlocks = 0, clientBlocks = 0, correctNonAir = 0;
        for (IntBoundingBox box : boxes) {
            int startY = Math.max(box.minY(), minY);
            int endY = Math.min(box.maxY(), maxY - 1);
            for (int y = startY; y <= endY; y++) {
                if (Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
                int localY = y & 15;
                int section = (y - minY) >> 4;
                LevelChunkSection actualSection = actual[section];
                LevelChunkSection expectedSection = expected[section];
                for (int z = box.minZ(); z <= box.maxZ(); z++) {
                    int localZ = z & 15;
                    for (int x = box.minX(); x <= box.maxX(); x++) {
                        int localX = x & 15;
                        if (visited != null) {
                            int index = ((y - minY) << 8) | (localZ << 4) | localX;
                            if (visited.get(index)) continue;
                            visited.set(index);
                        }
                        BlockState found = actualSection.getBlockState(localX, localY, localZ);
                        BlockState want = expectedSection.getBlockState(localX, localY, localZ);
                        boolean wantAir = want.isAir();
                        boolean foundAir = found == want ? wantAir : found.isAir();
                        if (!wantAir) schematicBlocks++;
                        if (!foundAir) clientBlocks++;
                        if (found == want || (foundAir && wantAir)) {
                            correct.addTo(found, 1);
                            if (!samples.containsKey(found)) samples.put(found, new BlockPos(x, y, z));
                            if (!wantAir) correctNonAir++;
                        } else {
                            differences.add(new Difference(BlockPos.asLong(x, y, z), want, found));
                        }
                    }
                }
            }
        }
        return new ChunkComparison(correct, samples, differences, schematicBlocks, clientBlocks, correctNonAir);
    }
}
