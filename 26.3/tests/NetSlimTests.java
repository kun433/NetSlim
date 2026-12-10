package com.netslim.tests;

import com.netslim.PacketKind;
import com.netslim.SectionGrouper;
import com.netslim.Settings;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import org.bukkit.configuration.file.YamlConfiguration;

import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

public final class NetSlimTests {

    private static int passed;
    private static final List<String> failures = new ArrayList<>();

    public static void main(String[] args) {
        String nmsJar = args.length > 0 ? args[0] : "lib/server/purpur-26.3-nms.jar";

        try {
            testKnownClassification();
            testJarCoverage(nmsJar);
            testSectionGrouping();
            testPressureLadder();
            testDefaults();
        } catch (Throwable throwable) {
            failures.add("uncaught: " + throwable);
            throwable.printStackTrace();
        }

        System.out.println();
        if (failures.isEmpty()) {
            System.out.println("PASS " + passed + " checks");
        } else {
            System.out.println("FAIL " + failures.size() + " / " + (passed + failures.size()) + " checks");
            for (String failure : failures) {
                System.out.println("  - " + failure);
            }
            System.exit(1);
        }
    }

    private static void testKnownClassification() {
        expect("block update", PacketKind.BLOCK_UPDATE, "ClientboundBlockUpdatePacket");
        expect("section block update", PacketKind.SECTION_BLOCK_UPDATE, "ClientboundSectionBlocksUpdatePacket");
        expect("block entity data", PacketKind.BLOCK_ENTITY_DATA, "ClientboundBlockEntityDataPacket");
        expect("entity data", PacketKind.ENTITY_DATA, "ClientboundSetEntityDataPacket");
        expect("animate", PacketKind.ANIMATE, "ClientboundAnimatePacket");
        expect("swing", PacketKind.SWING, "ClientboundSwingAnimationPacket");
        expect("particles", PacketKind.PARTICLES, "ClientboundLevelParticlesPacket");
        expect("sound", PacketKind.SOUND, "ClientboundSoundPacket");
        expect("level event", PacketKind.LEVEL_EVENT, "ClientboundLevelEventPacket");
        expect("time update", PacketKind.TIME_UPDATE, "ClientboundSetTimePacket");
        expect("bundle", PacketKind.BUNDLE, "ClientboundBundlePacket");

        expect("chunk", PacketKind.CRITICAL, "ClientboundLevelChunkWithLightPacket");
        expect("light", PacketKind.CRITICAL, "ClientboundLightUpdatePacket");
        expect("container content", PacketKind.CRITICAL, "ClientboundContainerSetContentPacket");
        expect("container slot", PacketKind.CRITICAL, "ClientboundContainerSetSlotPacket");
        expect("health", PacketKind.CRITICAL, "ClientboundSetHealthPacket");
        expect("teleport", PacketKind.CRITICAL, "ClientboundPlayerPositionPacket");
        expect("system chat", PacketKind.CRITICAL, "ClientboundSystemChatPacket");
        expect("remove entities", PacketKind.CRITICAL, "ClientboundRemoveEntitiesPacket");
        expect("stop sound", PacketKind.CRITICAL, "ClientboundStopSoundPacket");
        expect("move entity pos", PacketKind.CRITICAL, "ClientboundMoveEntityPacket$Pos");
    }

    private static void testJarCoverage(String nmsJar) throws Exception {
        int total = 0;
        int critical = 0;
        int handled = 0;

        try (ZipFile zip = new ZipFile(nmsJar)) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                String path = entries.nextElement().getName();
                if (!path.startsWith("net/minecraft/network/protocol/game/Clientbound")) {
                    continue;
                }
                if (!path.endsWith(".class")) {
                    continue;
                }
                String simple = path.substring(path.lastIndexOf('/') + 1, path.length() - 6);
                if (simple.contains("$") || simple.endsWith("PacketData")) {
                    continue;
                }

                total++;
                String fqcn = path.substring(0, path.length() - 6).replace('/', '.');
                PacketKind kind = PacketKind.ofName(fqcn);
                check("classified " + simple, kind != null);
                if (kind == PacketKind.CRITICAL || kind == PacketKind.BUNDLE) {
                    critical++;
                } else {
                    handled++;
                }
            }
        }

        System.out.println("scanned " + total + " top-level Clientbound* packets");
        check("jar contains at least 120 clientbound packets (got " + total + ")", total >= 120);
        check("ten handled kinds are present (got " + handled + ")", handled >= 10);
        check("at least 3/4 of packets stay critical (" + critical + "/" + total + ")",
                critical * 4 >= total * 3);
    }

    private static void testSectionGrouping() {
        long p1 = BlockPos.asLong(0, 64, 0);
        long p2 = BlockPos.asLong(1, 64, 0);
        long p3 = BlockPos.asLong(16, 64, 0);

        Map<Long, String> pending = new HashMap<>();
        pending.put(p1, "a");
        pending.put(p2, "b");
        pending.put(p3, "c");

        List<SectionGrouper.Batch<String>> batches = SectionGrouper.group(pending);
        check("two section batches", batches.size() == 2);

        SectionGrouper.Batch<String> batch1 = findBySection(batches, p1);
        SectionGrouper.Batch<String> batch3 = findBySection(batches, p3);

        check("batch for p1 exists", batch1 != null);
        check("batch for p3 exists", batch3 != null);

        if (batch1 != null) {
            check("p1 batch has two states", batch1.states().size() == 2);
            check("p1 batch is multi", !batch1.single());
            check("p1 state a kept", "a".equals(batch1.states().get(relative(p1))));
            check("p1 state b kept", "b".equals(batch1.states().get(relative(p2))));
        }
        if (batch3 != null) {
            check("p3 batch is single", batch3.single());
            check("p3 singlePos", batch3.singlePos() == p3);
            check("p3 state c kept", "c".equals(batch3.states().get(relative(p3))));
        }

        pending.put(p1, "d");
        SectionGrouper.Batch<String> overwritten = findBySection(SectionGrouper.group(pending), p1);
        check("last state wins", overwritten != null && "d".equals(overwritten.states().get(relative(p1))));
    }

    private static void testPressureLadder() {
        check("level 0 keeps particles", !PacketKind.dropsAtLevel(PacketKind.PARTICLES, 0));
        check("level 1 drops particles", PacketKind.dropsAtLevel(PacketKind.PARTICLES, 1));
        check("level 1 keeps sound", !PacketKind.dropsAtLevel(PacketKind.SOUND, 1));
        check("level 2 drops sound", PacketKind.dropsAtLevel(PacketKind.SOUND, 2));
        check("level 2 drops world event", PacketKind.dropsAtLevel(PacketKind.LEVEL_EVENT, 2));
        check("level 2 drops swing", PacketKind.dropsAtLevel(PacketKind.SWING, 2));
        check("level 2 keeps time", !PacketKind.dropsAtLevel(PacketKind.TIME_UPDATE, 2));
        check("level 3 drops time", PacketKind.dropsAtLevel(PacketKind.TIME_UPDATE, 3));
        check("critical never drops", !PacketKind.dropsAtLevel(PacketKind.CRITICAL, 3));
        check("entity data never drops", !PacketKind.dropsAtLevel(PacketKind.ENTITY_DATA, 3));
        check("block update never drops", !PacketKind.dropsAtLevel(PacketKind.BLOCK_UPDATE, 3));
    }

    private static void testDefaults() {
        Settings settings = Settings.load(new YamlConfiguration());
        check("enabled by default", settings.enabled);
        check("coalesce block updates", settings.coalesceBlockUpdates);
        check("coalesce block entity data", settings.coalesceBlockEntityData);
        check("coalesce entity data", settings.coalesceEntityData);
        check("coalesce animate", settings.coalesceAnimate);
        check("trim particles", settings.trimParticles);
        check("particle distance 32", Math.abs(settings.particleMaxDistance - 32.0) < 1e-9);
        check("particle max count 0", settings.particleMaxCount == 0);
        check("keep always show", settings.particlesKeepAlwaysShow);
        check("sounds off by default", !settings.trimSounds);
        check("world events on", settings.trimWorldEvents);
        check("pressure on", settings.pressureEnabled);
        check("pressure warn bytes", settings.pressureWarnBytes == 16384L);
        check("pressure recover ticks", settings.pressureRecoverTicks == 40);
        check("level 3 off by default", !settings.allowLevel3);
        check("time throttle off by default", settings.timeUpdateInterval == 0);
    }

    private static void expect(String label, PacketKind expected, String simpleName) {
        PacketKind actual = PacketKind.ofName("net.minecraft.network.protocol.game." + simpleName);
        check(label + " -> " + expected + " (got " + actual + ")", expected == actual);
    }

    private static SectionGrouper.Batch<String> findBySection(List<SectionGrouper.Batch<String>> batches, long pos) {
        long section = SectionPos.blockToSection(pos);
        for (SectionGrouper.Batch<String> batch : batches) {
            if (batch.sectionPos() == section) {
                return batch;
            }
        }
        return null;
    }

    private static short relative(long pos) {
        return SectionPos.sectionRelativePos(BlockPos.of(pos));
    }

    private static void check(String label, boolean condition) {
        if (condition) {
            passed++;
        } else {
            failures.add(label);
        }
    }
}
