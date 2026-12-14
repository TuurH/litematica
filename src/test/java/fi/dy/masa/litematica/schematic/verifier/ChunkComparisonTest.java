package fi.dy.masa.litematica.schematic.verifier;

import java.util.List;

import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import fi.dy.masa.malilib.util.position.IntBoundingBox;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ChunkComparisonTest
{
    @BeforeAll
    static void bootstrapMinecraft()
    {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static LevelChunkSection section()
    {
        return new LevelChunkSection(
                new PalettedContainer<>(Blocks.AIR.defaultBlockState(), Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY)),
                null);
    }

    @Test
    void clipsOverlappingBoxesAndCountsEachPositionOnce()
    {
        LevelChunkSection actual = section();
        LevelChunkSection expected = section();
        var stone = Blocks.STONE.defaultBlockState();
        var air = Blocks.AIR.defaultBlockState();
        actual.setBlockState(0, 0, 0, stone);
        expected.setBlockState(0, 0, 0, stone);
        expected.setBlockState(1, 15, 0, stone);
        expected.setBlockState(0, 1, 0, Blocks.CAVE_AIR.defaultBlockState());

        var result = ChunkComparison.compare(new LevelChunkSection[]{actual}, new LevelChunkSection[]{expected}, List.of(
                new IntBoundingBox(-32, -65, -16, -31, -49, -16),
                new IntBoundingBox(-31, -49, -16, -31, -48, -16)), -64, -48);

        assertEquals(2, result.schematicBlocks());
        assertEquals(1, result.clientBlocks());
        assertEquals(1, result.correctNonAir());
        assertEquals(1, result.correct().get(stone));
        assertEquals(30, result.correct().get(air));
        assertEquals(List.of(new ChunkComparison.Difference(BlockPos.asLong(-31, -49, -16), stone, air)),
                     result.differences());
    }

    @Test
    void countsASingleBoxAcrossASectionBoundary()
    {
        LevelChunkSection actualLower = section();
        LevelChunkSection actualUpper = section();
        LevelChunkSection expectedLower = section();
        LevelChunkSection expectedUpper = section();
        var stone = Blocks.STONE.defaultBlockState();
        var air = Blocks.AIR.defaultBlockState();
        actualUpper.setBlockState(15, 0, 15, stone);

        var result = ChunkComparison.compare(new LevelChunkSection[]{actualLower, actualUpper},
                new LevelChunkSection[]{expectedLower, expectedUpper},
                List.of(new IntBoundingBox(15, -49, 15, 15, -48, 15)), -64, -32);

        assertEquals(1, result.correct().get(air));
        assertEquals(new BlockPos(15, -49, 15), result.samples().get(air));
        assertEquals(List.of(new ChunkComparison.Difference(BlockPos.asLong(15, -48, 15), air, stone)),
                     result.differences());
    }
}
