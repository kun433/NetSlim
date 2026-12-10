package com.netslim;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundLevelParticlesPacket;
import net.minecraft.network.protocol.game.ClientboundSetTimePacket;

/**
 * 出站过滤器。
 *
 * <p>安装在 {@code packet_handler} 之前，出站方向先于 encoder 经过这里，
 * 因此拿到的是未序列化的 {@link Packet} 对象。</p>
 *
 * <p>处理顺序：</p>
 * <ol>
 *   <li>关键包：先按序 flush 合并缓存，再原样放行，保证状态类包不被延迟；</li>
 *   <li>压力判定：队列吃紧时按等级丢弃装饰性包；</li>
 *   <li>距离/数量裁剪；</li>
 *   <li>可合并的包进入缓存，tick 末统一发出。</li>
 * </ol>
 */
public final class Outbound extends ChannelOutboundHandlerAdapter {

    public static final String NAME = "netslim";

    private final NetSlimPlugin plugin;
    private volatile PlayerNet net;

    public Outbound(NetSlimPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
        if (!(msg instanceof Packet<?> packet)) {
            ctx.write(msg, promise);
            return;
        }

        Settings settings = this.plugin.settings();
        if (!settings.enabled) {
            ctx.write(msg, promise);
            return;
        }

        PlayerNet playerNet = this.resolve(ctx);
        if (playerNet == null) {
            ctx.write(msg, promise);
            return;
        }

        playerNet.countPacket();
        PacketKind kind = PacketKind.of(packet.getClass());
        playerNet.countKind(kind);

        if (kind == PacketKind.CRITICAL || kind == PacketKind.BUNDLE) {
            playerNet.flushPending(ctx, this.plugin.currentTick(), settings);
            ctx.write(msg, promise);
            return;
        }

        int level = playerNet.pressureLevel(settings);
        if (playerNet.shouldDrop(packet, kind, level, settings)) {
            if (level > 0) {
                playerNet.countPressureDropped();
            } else {
                playerNet.countTrimmed();
            }
            promise.setSuccess();
            return;
        }

        if (kind == PacketKind.PARTICLES && settings.particleMaxCount > 0) {
            ClientboundLevelParticlesPacket particles = (ClientboundLevelParticlesPacket) packet;
            if (particles.count() > settings.particleMaxCount) {
                ctx.write(PlayerNet.shrinkParticles(particles, settings.particleMaxCount), promise);
                return;
            }
        }

        if (kind == PacketKind.TIME_UPDATE && settings.timeUpdateInterval > 0) {
            playerNet.stashTime((ClientboundSetTimePacket) packet);
            promise.setSuccess();
            return;
        }

        if (settings.coalesce(kind) && playerNet.offer(packet, kind, settings)) {
            playerNet.countCoalesced();
            promise.setSuccess();
            return;
        }

        ctx.write(msg, promise);
    }

    private PlayerNet resolve(ChannelHandlerContext ctx) {
        PlayerNet cached = this.net;
        if (cached != null && cached.active()) {
            return cached;
        }

        // 玩家 join 时由主线程把 PlayerNet 挂到 channel 属性上；
        // 握手/config 阶段属性为空，直接放行。
        PlayerNet resolved = ctx.channel().attr(PlayerNet.ATTR).get();
        if (resolved != null && resolved.active()) {
            this.net = resolved;
            return resolved;
        }
        return null;
    }
}
