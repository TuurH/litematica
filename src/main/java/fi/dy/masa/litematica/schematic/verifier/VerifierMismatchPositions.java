package fi.dy.masa.litematica.schematic.verifier;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.PriorityQueue;
import java.util.function.LongConsumer;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;

import fi.dy.masa.litematica.schematic.verifier.SchematicVerifier.MismatchRenderPos;
import fi.dy.masa.litematica.schematic.verifier.SchematicVerifier.MismatchType;

final class VerifierMismatchPositions
{
    private static final Comparator<Marker> NEAREST_FIRST = Comparator.comparingLong(Marker::distance)
            .thenComparingInt(marker -> renderPriority(marker.type))
            .thenComparingLong(Marker::position);

    private final MismatchType type;
    private final Long2ObjectOpenHashMap<ChunkPositions> chunks = new Long2ObjectOpenHashMap<>();
    private int size;

    VerifierMismatchPositions(MismatchType type)
    {
        this.type = type;
    }

    void add(long chunkKey, long position)
    {
        this.chunks.computeIfAbsent(chunkKey, key -> new ChunkPositions()).add(position);
        this.size++;
    }

    boolean removeChunk(long chunkKey)
    {
        ChunkPositions removed = this.chunks.remove(chunkKey);
        if (removed == null)
        {
            return false;
        }
        this.size -= removed.positions.size();
        return this.size == 0;
    }

    int size()
    {
        return this.size;
    }

    void forEach(LongConsumer action)
    {
        for (ChunkPositions chunk : this.chunks.values())
        {
            chunk.positions.forEach(action);
        }
    }

    static List<MismatchRenderPos> closest(Collection<VerifierMismatchPositions> groups, BlockPos center, int limit)
    {
        if (limit <= 0 || groups.isEmpty())
        {
            return List.of();
        }

        List<Candidate> candidates = new ArrayList<>();
        for (VerifierMismatchPositions group : groups)
        {
            var chunks = group.chunks.long2ObjectEntrySet().fastIterator();
            while (chunks.hasNext())
            {
                var chunk = chunks.next();
                ChunkPositions positions = chunk.getValue();
                candidates.add(new Candidate(group.type, positions, positions.lowerBound(center, chunk.getLongKey())));
            }
        }

        // Visit the nearest possible chunks first. Once the heap is full, a farther chunk
        // cannot change the result unless it can tie the farthest retained marker.
        PriorityQueue<Candidate> pending = new PriorityQueue<>(candidates);
        PriorityQueue<Marker> nearest = new PriorityQueue<>(NEAREST_FIRST.reversed());
        while (!pending.isEmpty() && (nearest.size() < limit || pending.peek().lowerBound <= nearest.element().distance))
        {
            Candidate candidate = pending.remove();
            var positions = candidate.chunk.positions.iterator();
            while (positions.hasNext())
            {
                long position = positions.nextLong();
                long distance = squaredDistance(center, position);
                if (nearest.size() < limit)
                {
                    nearest.add(new Marker(candidate.type, position, distance));
                }
                else
                {
                    Marker farthest = nearest.element();
                    if (distance <= farthest.distance)
                    {
                        Marker marker = new Marker(candidate.type, position, distance);
                        if (NEAREST_FIRST.compare(marker, farthest) < 0)
                        {
                            nearest.remove();
                            nearest.add(marker);
                        }
                    }
                }
            }
        }

        List<Marker> sorted = new ArrayList<>(nearest);
        sorted.sort(NEAREST_FIRST);
        List<MismatchRenderPos> result = new ArrayList<>(sorted.size());
        for (Marker marker : sorted)
        {
            result.add(new MismatchRenderPos(marker.type, BlockPos.of(marker.position)));
        }
        return result;
    }

    private static int renderPriority(MismatchType type)
    {
        return switch (type)
        {
            case WRONG_BLOCK -> 0;
            case DIFF_BLOCK -> 1;
            case WRONG_STATE -> 2;
            case EXTRA -> 3;
            case MISSING -> 4;
            default -> 5;
        };
    }

    private static long squaredDistance(BlockPos center, long position)
    {
        return square((long) center.getX() - BlockPos.getX(position)) +
               square((long) center.getY() - BlockPos.getY(position)) +
               square((long) center.getZ() - BlockPos.getZ(position));
    }

    private static long distanceToInterval(int value, int min, int max)
    {
        return value < min ? (long) min - value : Math.max(0L, (long) value - max);
    }

    private static long square(long value)
    {
        return value * value;
    }

    private static final class ChunkPositions
    {
        final LongArrayList positions = new LongArrayList();
        int minY = Integer.MAX_VALUE;
        int maxY = Integer.MIN_VALUE;

        void add(long position)
        {
            this.positions.add(position);
            int y = BlockPos.getY(position);
            this.minY = Math.min(this.minY, y);
            this.maxY = Math.max(this.maxY, y);
        }

        long lowerBound(BlockPos center, long chunkKey)
        {
            int minX = ChunkPos.getX(chunkKey) << 4;
            int minZ = ChunkPos.getZ(chunkKey) << 4;
            return square(distanceToInterval(center.getX(), minX, minX + 15)) +
                   square(distanceToInterval(center.getY(), this.minY, this.maxY)) +
                   square(distanceToInterval(center.getZ(), minZ, minZ + 15));
        }
    }

    private record Candidate(MismatchType type, ChunkPositions chunk, long lowerBound) implements Comparable<Candidate>
    {
        @Override
        public int compareTo(Candidate other)
        {
            return Long.compare(this.lowerBound, other.lowerBound);
        }
    }

    private record Marker(MismatchType type, long position, long distance) {}
}
