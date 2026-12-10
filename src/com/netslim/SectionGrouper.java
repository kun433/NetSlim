package com.netslim;

import it.unimi.dsi.fastutil.shorts.Short2ObjectMap;
import it.unimi.dsi.fastutil.shorts.Short2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 把一个 tick 内收集到的方块变化按 16×16×16 区段分组。
 *
 * <p>分组后单点变化仍然发 {@code ClientboundBlockUpdatePacket}，
 * 多点变化发一个 {@code ClientboundSectionBlocksUpdatePacket}，
 * 包数从“每个方块一个包”降到“每个区段一个包”。</p>
 */
public final class SectionGrouper {

    /**
     * @param sectionPos 区段坐标（{@link SectionPos#asLong()} 编码）
     * @param states     区段内相对坐标 -> 最终方块状态
     * @param singlePos  只有一个变化时对应的绝对坐标，否则无意义
     * @param single     是否只有一个变化
     */
    public record Batch<V>(long sectionPos, Short2ObjectMap<V> states, long singlePos, boolean single) {
    }

    private SectionGrouper() {
    }

    public static <V> List<Batch<V>> group(Map<Long, V> pending) {
        if (pending.isEmpty()) {
            return List.of();
        }

        Map<Long, Builder<V>> bySection = new LinkedHashMap<>();
        for (Map.Entry<Long, V> entry : pending.entrySet()) {
            long posLong = entry.getKey();
            long sectionLong = SectionPos.blockToSection(posLong);
            bySection.computeIfAbsent(sectionLong, Builder::new).put(posLong, entry.getValue());
        }

        List<Batch<V>> batches = new ArrayList<>(bySection.size());
        for (Builder<V> builder : bySection.values()) {
            batches.add(builder.build());
        }
        batches.sort(Comparator.comparingLong(Batch::sectionPos));
        return batches;
    }

    private static final class Builder<V> {
        private final long sectionPos;
        private final Short2ObjectMap<V> states = new Short2ObjectOpenHashMap<>();
        private long singlePos;
        private int count;

        private Builder(long sectionPos) {
            this.sectionPos = sectionPos;
        }

        private void put(long posLong, V state) {
            BlockPos pos = BlockPos.of(posLong);
            short relative = SectionPos.sectionRelativePos(pos);
            this.states.put(relative, state);
            if (this.count == 0) {
                this.singlePos = posLong;
            }
            this.count++;
        }

        private Batch<V> build() {
            return new Batch<>(this.sectionPos, this.states, this.singlePos, this.count == 1);
        }
    }
}
