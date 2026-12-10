package com.netslim;

import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import net.kyori.adventure.key.Key;
import net.minecraft.network.protocol.Packet;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;
import org.bukkit.event.HandlerList;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public final class NetSlimPlugin extends JavaPlugin {

    private static final Key CHANNEL_KEY = Key.key("netslim", "outbound");

    private final Map<UUID, PlayerNet> nets = new ConcurrentHashMap<>();
    private volatile Settings settings;
    private volatile long tick;
    private BukkitTask tickTask;
    private PlayerListener listener;
    private long lastStatsLog;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        this.settings = Settings.load(getConfig());

        io.papermc.paper.network.ChannelInitializeListenerHolder.addListener(CHANNEL_KEY, this::install);
        this.listener = new PlayerListener(this);
        getServer().getPluginManager().registerEvents(this.listener, this);

        CommandHandler command = new CommandHandler(this);
        if (getCommand("netslim") != null) {
            getCommand("netslim").setExecutor(command);
            getCommand("netslim").setTabCompleter(command);
        }

        this.tickTask = getServer().getScheduler().runTaskTimer(this, this::tick, 1L, 1L);
        getLogger().info("NetSlim enabled (26.4): coalescing + backpressure-aware trimming");
    }

    @Override
    public void onDisable() {
        try {
            io.papermc.paper.network.ChannelInitializeListenerHolder.removeListener(CHANNEL_KEY);
        } catch (Throwable ignored) {
            // 服务端关闭阶段可能已经清理
        }

        if (this.tickTask != null) {
            this.tickTask.cancel();
            this.tickTask = null;
        }
        if (this.listener != null) {
            HandlerList.unregisterAll(this.listener);
            this.listener = null;
        }

        for (PlayerNet net : this.nets.values()) {
            Channel channel = net.channel();
            if (channel == null) {
                continue;
            }
            try {
                channel.eventLoop().execute(() -> {
                    try {
                        if (channel.pipeline().get(Outbound.NAME) != null) {
                            channel.pipeline().remove(Outbound.NAME);
                        }
                    } catch (Throwable ignored) {
                        // 通道已关闭
                    }
                });
            } catch (Throwable ignored) {
                // 事件循环已终止
            }
        }
        this.nets.clear();
    }

    private void install(Channel channel) {
        try {
            if (channel.pipeline().get(Outbound.NAME) != null) {
                return;
            }
            Outbound handler = new Outbound(this);
            if (channel.pipeline().get("packet_handler") != null) {
                channel.pipeline().addBefore("packet_handler", Outbound.NAME, handler);
            } else {
                // 出站方向 tail -> last，仍然先于 encoder。
                channel.pipeline().addLast(Outbound.NAME, handler);
            }
            if (this.settings.debug) {
                getLogger().info("Hooked channel " + channel.remoteAddress());
            }
        } catch (Throwable throwable) {
            getLogger().warning("Failed to hook channel: " + throwable);
        }
    }

    // ------------------------------------------------------------------
    // tick
    // ------------------------------------------------------------------

    private void tick() {
        this.tick++;
        Settings current = this.settings;

        for (PlayerNet net : this.nets.values()) {
            net.updateTick(this.tick);
            net.snapshot();
            net.cleanupEntityData();

            Channel channel = net.channel();
            if (channel == null || !channel.isActive()) {
                continue;
            }

            List<Packet<?>> packets = net.buildPending(this.tick, current);
            if (packets.isEmpty()) {
                continue;
            }

            try {
                channel.eventLoop().execute(() -> {
                    ChannelHandlerContext context = channel.pipeline().context(Outbound.NAME);
                    if (context == null) {
                        return;
                    }
                    for (Packet<?> packet : packets) {
                        context.write(packet);
                    }
                    context.flush();
                });
            } catch (Throwable ignored) {
                // 通道刚好关闭
            }
        }

        logStats(current);
    }

    private void logStats(Settings current) {
        if (current.statsIntervalSeconds <= 0) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - this.lastStatsLog < current.statsIntervalSeconds * 1000L) {
            return;
        }
        this.lastStatsLog = now;

        long packets = 0;
        long coalesced = 0;
        long trimmed = 0;
        long pressure = 0;
        for (PlayerNet net : this.nets.values()) {
            packets += net.packets();
            coalesced += net.coalesced();
            trimmed += net.trimmed();
            pressure += net.pressureDropped();
        }
        getLogger().info("players=" + this.nets.size()
                + " packets=" + packets
                + " coalesced=" + coalesced
                + " trimmed=" + trimmed
                + " pressureDropped=" + pressure);
    }

    // ------------------------------------------------------------------
    // 玩家状态
    // ------------------------------------------------------------------

    public void track(Player player) {
        PlayerNet net = this.nets.computeIfAbsent(player.getUniqueId(), id -> new PlayerNet(id, player.getName()));
        if (player instanceof CraftPlayer craft) {
            net.bind(craft.getHandle());
        }
    }

    public void removeNet(Player player) {
        this.nets.remove(player.getUniqueId());
    }

    public Collection<PlayerNet> nets() {
        return this.nets.values();
    }

    public PlayerNet net(UUID uuid) {
        return this.nets.get(uuid);
    }

    // ------------------------------------------------------------------
    // 配置
    // ------------------------------------------------------------------

    public Settings settings() {
        return this.settings;
    }

    public long currentTick() {
        return this.tick;
    }

    public void reloadSettings() {
        reloadConfig();
        this.settings = Settings.load(getConfig());
    }

    public boolean toggleDebug() {
        boolean next = !this.settings.debug;
        getConfig().set("debug", next);
        saveConfig();
        reloadSettings();
        return next;
    }
}
