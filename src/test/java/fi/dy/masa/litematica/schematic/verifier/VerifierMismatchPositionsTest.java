package fi.dy.masa.litematica.schematic.verifier;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Test;

import fi.dy.masa.litematica.schematic.verifier.SchematicVerifier.MismatchRenderPos;
import fi.dy.masa.litematica.schematic.verifier.SchematicVerifier.MismatchType;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VerifierMismatchPositionsTest
{
    @Test
    void matchesAnExhaustiveSearchAcrossNegativeChunksAndDifferentHeights()
    {
        VerifierMismatchPositions missing = new VerifierMismatchPositions(MismatchType.MISSING);
        List<MismatchRenderPos> all = new ArrayList<>();
        for (int z = -256; z < 320; z++)
        {
            for (int x = -384; x < 384; x++)
            {
                BlockPos pos = new BlockPos(x, 100 + ((x * 3 + z) & 63), z);
                add(missing, pos);
                all.add(new MismatchRenderPos(MismatchType.MISSING, pos));
            }
        }

        for (BlockPos center : List.of(new BlockPos(-16, 120, -17), new BlockPos(280, 220, 256)))
        {
            var expected = all.stream().sorted(Comparator
                    .comparingDouble((MismatchRenderPos marker) -> marker.pos().distSqr(center))
                    .thenComparingLong(marker -> marker.pos().asLong())).limit(80).toList();
            assertEquals(expected, VerifierMismatchPositions.closest(List.of(missing), center, 80));
        }
    }

    @Test
    void keepsCategoryPriorityAtAChunkBoundaryWhenDistancesTie()
    {
        VerifierMismatchPositions extra = new VerifierMismatchPositions(MismatchType.EXTRA);
        VerifierMismatchPositions missing = new VerifierMismatchPositions(MismatchType.MISSING);
        BlockPos center = new BlockPos(16, 64, 0);
        BlockPos extraPosition = new BlockPos(15, 64, 0);
        add(extra, extraPosition);
        add(missing, new BlockPos(17, 64, 0));

        assertEquals(List.of(new MismatchRenderPos(MismatchType.EXTRA, extraPosition)),
                     VerifierMismatchPositions.closest(List.of(missing, extra), center, 1));
    }

    @Test
    void removingAndRecheckingOneChunkKeepsTheOtherMarkers()
    {
        VerifierMismatchPositions missing = new VerifierMismatchPositions(MismatchType.MISSING);
        BlockPos first = new BlockPos(-16, -12, -16);
        BlockPos second = new BlockPos(16, 24, 16);
        add(missing, first);
        add(missing, second);
        long firstChunk = ChunkPos.containing(first).pack();
        assertFalse(missing.removeChunk(firstChunk));
        assertEquals(1, missing.size());
        assertEquals(List.of(new MismatchRenderPos(MismatchType.MISSING, second)),
                     VerifierMismatchPositions.closest(List.of(missing), first, 20));

        BlockPos replacement = first.above();
        add(missing, replacement);
        assertEquals(2, missing.size());
        assertEquals(List.of(new MismatchRenderPos(MismatchType.MISSING, replacement),
                             new MismatchRenderPos(MismatchType.MISSING, second)),
                     VerifierMismatchPositions.closest(List.of(missing), first, 20));

        assertFalse(missing.removeChunk(firstChunk));
        assertTrue(missing.removeChunk(ChunkPos.containing(second).pack()));
        assertEquals(0, missing.size());
        assertEquals(List.of(), VerifierMismatchPositions.closest(List.of(missing), first, 20));
    }

    private static void add(VerifierMismatchPositions group, BlockPos pos)
    {
        group.add(ChunkPos.containing(pos).pack(), pos.asLong());
    }
}
