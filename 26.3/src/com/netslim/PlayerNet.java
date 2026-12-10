package com.netslim;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.util.AttributeKey;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundAnimatePacket;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundLevelEventPacket;
import net.minecraft.network.protocol.game.ClientboundLevelParticlesPacket;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetTimePacket;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.network.protocol.game.ClientboundSwingAnimationPacket;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.state.BlockState;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;

/**
 * 单个玩家的下行状态：位置快照、压力等级、待合并缓存与计数。
 *
 * <p>缓存字段用并发容器，因为写入发生在 Netty 事件循环线程，排空发生在主线程；
 * 排空使用迭代器 remove，弱一致但不会丢包：并发写入的项最迟下一 tick 被看到。</p>
 */
public final class PlayerNet {

    /** 管道属性：把玩家状态直接挂在 channel 上，出站线程无需解析 packet_handler。 */
    public static final AttributeKey<PlayerNet> ATTR = AttributeKey.valueOf("netslim.player");

    private final UUID uuid;
    private volatile String name;
    private volatile Channel channel;
    private volatile ServerPlayer serverPlayer;

    /** 主线程每 tick 更新的位置快照，网络线程只读。 */
    private volatile double x;
    private volatile double y;
    private volatile double z;
    private volatile int entityId = -1;
    private volatile int pressureLevel;
    private volatile int downgradeCandidate = -1;
    private volatile long candidateSince;
    private volatile long pressureNow;

    private final ConcurrentHashMap<Long, BlockState> pendingBlocks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, ClientboundBlockEntityDataPacket> pendingBlockEntities = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, ConcurrentHashMap<Integer, SynchedEntityData.DataValue<?>>> pendingEntityData = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Integer, ClientboundAnimatePacket> pendingAnimates = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, ClientboundSwingAnimationPacket> pendingSwings = new ConcurrentHashMap<>();
    private final AtomicReference<ClientboundSetTimePacket> pendingTime = new AtomicReference<>();

    private final LongAdder packets = new LongAdder();
    private final LongAdder coalesced = new LongAdder();
    private final LongAdder trimmed = new LongAdder();
    private final LongAdder pressureDropped = new LongAdder();
    private final LongAdder[] byKind = new LongAdder[PacketKind.values().length];

    PlayerNet(UUID uuid, String name) {
        this.uuid = uuid;
        this.name = name;
        for (int i = 0; i < this.byKind.length; i++) {
            this.byKind[i] = new LongAdder();
        }
    }

    // ------------------------------------------------------------------
    // 绑定与快照
    // ------------------------------------------------------------------

    void bind(ServerPlayer player) {
        this.serverPlayer = player;
        try {
            Channel ch = player.connection.connection.channel;
            this.channel = ch;
            if (ch != null) {
                ch.attr(ATTR).set(this);
            }
        } catch (Throwable ignored) {
            this.channel = null;
        }
        this.entityId = player.getId();
    }

    void snapshot() {
        ServerPlayer player = this.serverPlayer;
        if (player == null) {
            return;
        }
        this.x = player.getX();
        this.y = player.getY();
        this.z = player.getZ();
        this.entityId = player.getId();
    }

    void cleanupEntityData() {
        this.pendingEntityData.entrySet().removeIf(entry -> entry.getValue().isEmpty());
    }

    public UUID uuid() {
        return this.uuid;
    }

    public String name() {
        return this.name;
    }

    public Channel channel() {
        return this.channel;
    }

    public boolean active() {
        Channel ch = this.channel;
        return ch != null && ch.isActive();
    }

    public int entityId() {
        return this.entityId;
    }

    // ------------------------------------------------------------------
    // 压力等级
    // ------------------------------------------------------------------

    /**
     * 根据 Netty 出站队列水位计算压力等级。
     *
     * <p>0 = 正常，1 = 接近高水位，2 = 已不可写，3 = 可选的时间包降级。
     * 升级立即生效，降级需要连续 {@code recover-ticks} 个 tick 满足条件。</p>
     */
    int pressureLevel(Settings settings) {
        if (!settings.pressureEnabled) {
            return 0;
        }
        Channel ch = this.channel;
        if (ch == null) {
            return 0;
        }

        int target;
        if (!ch.isWritable()) {
            target = settings.allowLevel3 ? 3 : 2;
        } else if (ch.bytesBeforeUnwritable() < settings.pressureWarnBytes) {
            target = 1;
        } else {
            target = 0;
        }

        long now = this.pressureNow;
        int current = this.pressureLevel;
        if (target > current) {
            this.pressureLevel = target;
            this.downgradeCandidate = -1;
            return target;
        }
        if (target < current) {
            if (this.downgradeCandidate != target) {
                this.downgradeCandidate = target;
                this.candidateSince = now;
            } else if (now - this.candidateSince >= settings.pressureRecoverTicks) {
                this.pressureLevel = target;
                this.downgradeCandidate = -1;
                return target;
            }
        } else {
            this.downgradeCandidate = -1;
        }
        return current;
    }

    void updateTick(long tick) {
        this.pressureNow = tick;
    }

    public int currentPressureLevel() {
        return this.pressureLevel;
    }

    // ------------------------------------------------------------------
    // 丢弃判定
    // ------------------------------------------------------------------

    boolean shouldDrop(Packet<?> packet, PacketKind kind, int level, Settings settings) {
        boolean mayDrop = PacketKind.dropsAtLevel(kind, level);
        return switch (kind) {
            case PARTICLES -> {
                ClientboundLevelParticlesPacket particles = (ClientboundLevelParticlesPacket) packet;
                boolean protectedParticle = settings.particlesKeepAlwaysShow
                        && (particles.alwaysShow() || particles.overrideLimiter());
                if (mayDrop) {
                    yield !protectedParticle;
                }
                if (!settings.trimParticles || protectedParticle) {
                    yield false;
                }
                double max = settings.particleMaxDistance;
                yield this.distanceSq(particles.x(), particles.y(), particles.z()) > max * max;
            }
            case SOUND -> {
                if (mayDrop) {
                    yield true;
                }
                if (!settings.trimSounds) {
                    yield false;
                }
                ClientboundSoundPacket sound = (ClientboundSoundPacket) packet;
                if (sound.getVolume() > settings.soundMaxVolume) {
                    yield false;
                }
                double max = settings.soundMaxDistance;
                yield this.distanceSq(sound.getX(), sound.getY(), sound.getZ()) > max * max;
            }
            case LEVEL_EVENT -> {
                ClientboundLevelEventPacket event = (ClientboundLevelEventPacket) packet;
                if (event.isGlobalEvent()) {
                    yield false;
                }
                if (mayDrop) {
                    yield true;
                }
                if (!settings.trimWorldEvents) {
                    yield false;
                }
                BlockPos pos = event.getPos();
                double max = settings.worldEventMaxDistance;
                yield this.distanceSq(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5) > max * max;
            }
            case ANIMATE -> {
                if (!mayDrop) {
                    yield false;
                }
                ClientboundAnimatePacket animate = (ClientboundAnimatePacket) packet;
                yield animate.getAction() == ClientboundAnimatePacket.WAKE_UP && animate.getId() != this.entityId;
            }
            case SWING -> {
                if (!mayDrop) {
                    yield false;
                }
                ClientboundSwingAnimationPacket swing = (ClientboundSwingAnimationPacket) packet;
                yield swing.entityId() != this.entityId;
            }
            case TIME_UPDATE -> mayDrop;
            default -> false;
        };
    }

    private double distanceSq(double px, double py, double pz) {
        double dx = px - this.x;
        double dy = py - this.y;
        double dz = pz - this.z;
        return dx * dx + dy * dy + dz * dz;
    }

    // ------------------------------------------------------------------
    // 合并缓存
    // ------------------------------------------------------------------

    boolean offer(Packet<?> packet, PacketKind kind, Settings settings) {
        if (!settings.coalesce(kind)) {
            return false;
        }

        switch (kind) {
            case BLOCK_UPDATE -> {
                ClientboundBlockUpdatePacket update = (ClientboundBlockUpdatePacket) packet;
                this.pendingBlocks.put(update.getPos().asLong(), update.getBlockState());
                return true;
            }
            case SECTION_BLOCK_UPDATE -> {
                ClientboundSectionBlocksUpdatePacket update = (ClientboundSectionBlocksUpdatePacket) packet;
                update.runUpdates((pos, state) -> this.pendingBlocks.put(pos.asLong(), state));
                return true;
            }
            case BLOCK_ENTITY_DATA -> {
                ClientboundBlockEntityDataPacket data = (ClientboundBlockEntityDataPacket) packet;
                this.pendingBlockEntities.put(data.getPos().asLong(), data);
                return true;
            }
            case ENTITY_DATA -> {
                ClientboundSetEntityDataPacket data = (ClientboundSetEntityDataPacket) packet;
                if (data.packedItems().isEmpty()) {
                    return false;
                }
                ConcurrentHashMap<Integer, SynchedEntityData.DataValue<?>> values =
                        this.pendingEntityData.computeIfAbsent(data.id(), id -> new ConcurrentHashMap<>());
                for (SynchedEntityData.DataValue<?> value : data.packedItems()) {
                    values.put(value.id(), value);
                }
                return true;
            }
            case ANIMATE -> {
                ClientboundAnimatePacket animate = (ClientboundAnimatePacket) packet;
                if (animate.getAction() != ClientboundAnimatePacket.WAKE_UP) {
                    return false;
                }
                this.pendingAnimates.put(animate.getId(), animate);
                return true;
            }
            case SWING -> {
                ClientboundSwingAnimationPacket swing = (ClientboundSwingAnimationPacket) packet;
                long key = ((long) swing.entityId() << 1) | (swing.hand().ordinal() & 1L);
                this.pendingSwings.put(key, swing);
                return true;
            }
            default -> {
                return false;
            }
        }
    }

    void stashTime(ClientboundSetTimePacket packet) {
        this.pendingTime.set(packet);
    }

    static ClientboundLevelParticlesPacket shrinkParticles(ClientboundLevelParticlesPacket packet, int max) {
        return new ClientboundLevelParticlesPacket(
                packet.particle(),
                packet.overrideLimiter(),
                packet.alwaysShow(),
                packet.x(), packet.y(), packet.z(),
                packet.xDist(), packet.yDist(), packet.zDist(),
                packet.xMaxSpeed(), packet.yMaxSpeed(), packet.zMaxSpeed(),
                max,
                packet.randomizationType());
    }

    // ------------------------------------------------------------------
    // 排空
    // ------------------------------------------------------------------

    /**
     * 把缓存转成一个有序的包列表。
     *
     * <p>只操作不可变数据（BlockPos/SectionPos/BlockState/DataValue），
     * 主线程 tick 与 Netty 事件循环都可以调用；并发写入的项最迟下一 tick 被看到。</p>
     */
    List<Packet<?>> buildPending(long tick, Settings settings) {
        List<Packet<?>> out = new ArrayList<>();

        Map<Long, BlockState> blocks = drain(this.pendingBlocks);
        if (!blocks.isEmpty()) {
            for (var batch : SectionGrouper.group(blocks)) {
                if (batch.single()) {
                    BlockState state = batch.states().values().iterator().next();
                    out.add(new ClientboundBlockUpdatePacket(BlockPos.of(batch.singlePos()), state));
                } else {
                    out.add(new ClientboundSectionBlocksUpdatePacket(SectionPos.of(batch.sectionPos()), batch.states()));
                }
            }
        }

        for (ClientboundBlockEntityDataPacket packet : drain(this.pendingBlockEntities).values()) {
            out.add(packet);
        }

        for (Map.Entry<Integer, List<SynchedEntityData.DataValue<?>>> entry : drainEntityData().entrySet()) {
            out.add(new ClientboundSetEntityDataPacket(entry.getKey(), entry.getValue()));
        }

        for (ClientboundAnimatePacket packet : drain(this.pendingAnimates).values()) {
            out.add(packet);
        }

        for (ClientboundSwingAnimationPacket packet : drain(this.pendingSwings).values()) {
            out.add(packet);
        }

        if (settings.timeUpdateInterval > 0 && tick % settings.timeUpdateInterval == 0) {
            ClientboundSetTimePacket time = this.pendingTime.getAndSet(null);
            if (time != null) {
                out.add(time);
            }
        }

        return out;
    }

    void flushPending(ChannelHandlerContext ctx, long tick, Settings settings) {
        List<Packet<?>> packets = buildPending(tick, settings);
        if (packets.isEmpty()) {
            return;
        }
        for (Packet<?> packet : packets) {
            ctx.write(packet);
        }
        ctx.flush();
    }

    private Map<Integer, List<SynchedEntityData.DataValue<?>>> drainEntityData() {
        if (this.pendingEntityData.isEmpty()) {
            return Map.of();
        }
        Map<Integer, List<SynchedEntityData.DataValue<?>>> out = new HashMap<>();
        for (Map.Entry<Integer, ConcurrentHashMap<Integer, SynchedEntityData.DataValue<?>>> entry
                : this.pendingEntityData.entrySet()) {
            ConcurrentHashMap<Integer, SynchedEntityData.DataValue<?>> values = entry.getValue();
            if (values.isEmpty()) {
                continue;
            }
            List<SynchedEntityData.DataValue<?>> list = new ArrayList<>(values.size());
            for (var iterator = values.entrySet().iterator(); iterator.hasNext(); ) {
                list.add(iterator.next().getValue());
                iterator.remove();
            }
            if (!list.isEmpty()) {
                out.put(entry.getKey(), list);
            }
        }
        return out;
    }

    private static <K, V> Map<K, V> drain(ConcurrentHashMap<K, V> map) {
        if (map.isEmpty()) {
            return Map.of();
        }
        Map<K, V> out = new HashMap<>(map.size());
        for (var iterator = map.entrySet().iterator(); iterator.hasNext(); ) {
            Map.Entry<K, V> entry = iterator.next();
            out.put(entry.getKey(), entry.getValue());
            iterator.remove();
        }
        return out;
    }

    // ------------------------------------------------------------------
    // 计数
    // ------------------------------------------------------------------

    void countPacket() {
        this.packets.increment();
    }

    void countKind(PacketKind kind) {
        this.byKind[kind.ordinal()].increment();
    }

    void countCoalesced() {
        this.coalesced.increment();
    }

    void countTrimmed() {
        this.trimmed.increment();
    }

    void countPressureDropped() {
        this.pressureDropped.increment();
    }

    public long packets() {
        return this.packets.sum();
    }

    public long coalesced() {
        return this.coalesced.sum();
    }

    public long trimmed() {
        return this.trimmed.sum();
    }

    public long pressureDropped() {
        return this.pressureDropped.sum();
    }

    public long kindCount(PacketKind kind) {
        return this.byKind[kind.ordinal()].sum();
    }

    public void resetStats() {
        this.packets.reset();
        this.coalesced.reset();
        this.trimmed.reset();
        this.pressureDropped.reset();
        for (LongAdder adder : this.byKind) {
            adder.reset();
        }
    }
}
