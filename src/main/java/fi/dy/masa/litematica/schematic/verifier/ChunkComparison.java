package fi.dy.masa.litematica.schematic.verifier;

import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import fi.dy.masa.malilib.util.position.IntBoundingBox;

/** Owns section snapshots. No Minecraft world, renderer or item-cache access occurs on workers. */
public record ChunkComparison(Map<BlockState, Integer> correct, Map<BlockState, BlockPos> samples,
                              List<Difference> differences, int schematicBlocks, int clientBlocks, int correctNonAir) {
    public record Difference(BlockPos pos, BlockState expected, BlockState found) {}

    public static ChunkComparison compare(LevelChunkSection[] actual, LevelChunkSection[] expected,
                                           List<IntBoundingBox> boxes, int minY, int maxY) {
        Map<BlockState, Integer> correct = new HashMap<>();
        Map<BlockState, BlockPos> samples = new HashMap<>();
        List<Difference> differences = new ArrayList<>();
        BitSet visited = new BitSet();
        int schematicBlocks = 0, clientBlocks = 0, correctNonAir = 0;
        for (IntBoundingBox box : boxes) {
            for (int y = Math.max(box.minY(), minY); y <= Math.min(box.maxY(), maxY - 1); y++) {
                if (Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
                int section = (y - minY) >> 4;
                for (int z = box.minZ(); z <= box.maxZ(); z++) for (int x = box.minX(); x <= box.maxX(); x++) {
                    int index = ((y - minY) << 8) | ((z & 15) << 4) | (x & 15);
                    if (visited.get(index)) continue;
                    visited.set(index);
                    BlockState found = actual[section].getBlockState(x & 15, y & 15, z & 15);
                    BlockState want = expected[section].getBlockState(x & 15, y & 15, z & 15);
                    if (!want.isAir()) schematicBlocks++;
                    if (!found.isAir()) clientBlocks++;
                    if (found == want || (found.isAir() && want.isAir())) {
                        correct.merge(found, 1, Integer::sum);
                        if (!samples.containsKey(found)) samples.put(found, new BlockPos(x, y, z));
                        if (!want.isAir()) correctNonAir++;
                    } else differences.add(new Difference(new BlockPos(x, y, z), want, found));
                }
            }
        }
        return new ChunkComparison(correct, samples, differences, schematicBlocks, clientBlocks, correctNonAir);
    }
}
