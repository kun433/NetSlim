package com.netslim;

/**
 * 出站包分类。
 *
 * <p>白名单原则：这里没有明确列出的包一律归为 {@link #CRITICAL}，永不合并、永不裁剪、
 * 永不延迟。新增的 26.x 包默认走安全路径。</p>
 */
public enum PacketKind {

    /** 关键包：不合并、不裁剪、不延迟。 */
    CRITICAL(Priority.CRITICAL, false),
    /** 捆绑包：作为一个整体放行，内部原子性不破坏。 */
    BUNDLE(Priority.CRITICAL, false),

    /** 方块更新，可按坐标合并到 tick 末。 */
    BLOCK_UPDATE(Priority.IMPORTANT, true),
    /** 区块内多方块更新，可拆成 per-pos 后与单方块更新一起合并。 */
    SECTION_BLOCK_UPDATE(Priority.IMPORTANT, true),
    /** 方块实体 NBT，可按坐标只保留最后一份。 */
    BLOCK_ENTITY_DATA(Priority.IMPORTANT, true),
    /** 实体元数据，可按 DataValue id 合并。 */
    ENTITY_DATA(Priority.IMPORTANT, true),

    /** 挥手动画（旧包）。 */
    ANIMATE(Priority.DECORATIVE, true),
    /** 挥手动画（26.x 新包）。 */
    SWING(Priority.DECORATIVE, true),
    /** 粒子。 */
    PARTICLES(Priority.DECORATIVE, false),
    /** 世界音效。 */
    SOUND(Priority.DECORATIVE, false),
    /** 世界事件（非全局）。 */
    LEVEL_EVENT(Priority.DECORATIVE, false),
    /** 时间同步，可降频。 */
    TIME_UPDATE(Priority.DECORATIVE, false);

    public enum Priority {
        CRITICAL,
        IMPORTANT,
        DECORATIVE
    }

    private static final ClassValue<PacketKind> CACHE = new ClassValue<>() {
        @Override
        protected PacketKind computeValue(Class<?> type) {
            return ofName(type.getName());
        }
    };

    private final Priority priority;
    private final boolean coalescable;

    PacketKind(Priority priority, boolean coalescable) {
        this.priority = priority;
        this.coalescable = coalescable;
    }

    public Priority priority() {
        return this.priority;
    }

    public boolean coalescable() {
        return this.coalescable;
    }

    public boolean decorative() {
        return this.priority == Priority.DECORATIVE;
    }

    /**
     * 压力等级下该类包是否进入丢弃范围。
     *
     * <p>0 级永不允许丢弃；1 级先丢粒子；2 级再丢声音/世界事件/挥手；
     * 3 级（需显式开启）才考虑时间同步。</p>
     */
    public static boolean dropsAtLevel(PacketKind kind, int level) {
        if (level <= 0) {
            return false;
        }
        return switch (kind) {
            case PARTICLES -> level >= 1;
            case SOUND, LEVEL_EVENT, ANIMATE, SWING -> level >= 2;
            case TIME_UPDATE -> level >= 3;
            default -> false;
        };
    }

    public static PacketKind of(Class<?> type) {
        return CACHE.get(type);
    }

    /**
     * 按全限定类名分类。纯字符串判断，便于离线测试。
     */
    public static PacketKind ofName(String fqcn) {
        int dot = fqcn.lastIndexOf('.');
        String simple = dot >= 0 ? fqcn.substring(dot + 1) : fqcn;
        return switch (simple) {
            case "ClientboundBlockUpdatePacket" -> BLOCK_UPDATE;
            case "ClientboundSectionBlocksUpdatePacket" -> SECTION_BLOCK_UPDATE;
            case "ClientboundBlockEntityDataPacket" -> BLOCK_ENTITY_DATA;
            case "ClientboundSetEntityDataPacket" -> ENTITY_DATA;
            case "ClientboundAnimatePacket" -> ANIMATE;
            case "ClientboundSwingAnimationPacket" -> SWING;
            case "ClientboundLevelParticlesPacket" -> PARTICLES;
            case "ClientboundSoundPacket" -> SOUND;
            case "ClientboundLevelEventPacket" -> LEVEL_EVENT;
            case "ClientboundSetTimePacket" -> TIME_UPDATE;
            case "ClientboundBundlePacket" -> BUNDLE;
            default -> CRITICAL;
        };
    }
}
