package com.netslim;

import org.bukkit.configuration.file.FileConfiguration;

/**
 * 不可变配置快照。重载时整体替换，网络线程读到的要么是旧值要么是新值。
 */
public final class Settings {

    public final boolean enabled;
    public final boolean debug;

    public final boolean coalesceBlockUpdates;
    public final boolean coalesceBlockEntityData;
    public final boolean coalesceEntityData;
    public final boolean coalesceAnimate;

    public final boolean trimParticles;
    public final double particleMaxDistance;
    public final int particleMaxCount;
    public final boolean particlesKeepAlwaysShow;

    public final boolean trimSounds;
    public final double soundMaxDistance;
    public final float soundMaxVolume;

    public final boolean trimWorldEvents;
    public final double worldEventMaxDistance;

    public final boolean pressureEnabled;
    public final long pressureWarnBytes;
    public final int pressureRecoverTicks;
    public final boolean allowLevel3;

    public final int timeUpdateInterval;

    public final int statsIntervalSeconds;

    private Settings(FileConfiguration c) {
        this.enabled = c.getBoolean("enabled", true);
        this.debug = c.getBoolean("debug", false);

        this.coalesceBlockUpdates = c.getBoolean("coalesce.block-updates", true);
        this.coalesceBlockEntityData = c.getBoolean("coalesce.block-entity-data", true);
        this.coalesceEntityData = c.getBoolean("coalesce.entity-data", true);
        this.coalesceAnimate = c.getBoolean("coalesce.animate", true);

        this.trimParticles = c.getBoolean("trim.particles.enabled", true);
        this.particleMaxDistance = Math.max(0.0, c.getDouble("trim.particles.max-distance", 32.0));
        this.particleMaxCount = Math.max(0, c.getInt("trim.particles.max-count", 0));
        this.particlesKeepAlwaysShow = c.getBoolean("trim.particles.keep-always-show", true);

        this.trimSounds = c.getBoolean("trim.sounds.enabled", false);
        this.soundMaxDistance = Math.max(0.0, c.getDouble("trim.sounds.max-distance", 48.0));
        this.soundMaxVolume = (float) Math.max(0.0, c.getDouble("trim.sounds.max-volume", 1.0));

        this.trimWorldEvents = c.getBoolean("trim.world-events.enabled", true);
        this.worldEventMaxDistance = Math.max(0.0, c.getDouble("trim.world-events.max-distance", 48.0));

        this.pressureEnabled = c.getBoolean("pressure.enabled", true);
        this.pressureWarnBytes = Math.max(0L, c.getLong("pressure.warn-bytes", 16384L));
        this.pressureRecoverTicks = Math.max(1, c.getInt("pressure.recover-ticks", 40));
        this.allowLevel3 = c.getBoolean("pressure.allow-level-3", false);

        this.timeUpdateInterval = Math.max(0, c.getInt("throttle.time-update-interval", 0));
        this.statsIntervalSeconds = Math.max(0, c.getInt("stats.log-interval-seconds", 0));
    }

    public static Settings load(FileConfiguration configuration) {
        return new Settings(configuration);
    }

    public boolean coalesce(PacketKind kind) {
        return switch (kind) {
            case BLOCK_UPDATE, SECTION_BLOCK_UPDATE -> this.coalesceBlockUpdates;
            case BLOCK_ENTITY_DATA -> this.coalesceBlockEntityData;
            case ENTITY_DATA -> this.coalesceEntityData;
            case ANIMATE, SWING -> this.coalesceAnimate;
            default -> false;
        };
    }
}
