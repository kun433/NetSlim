# NetSlim

- `26.4/` — current sources & build for **Paper/Purpur 26.4** (`api-version: '26.4'`, Java 25), artifact `26.4/dist/NetSlim-1.0.0-26.4.jar`. Compiled against unobfuscated Paper 26.4 NMS.
- `26.3/` — 26.3 build, kept as historical record, no longer updated.

---

Outbound packet optimization for Paper/Purpur: coalesce redundant updates within a tick and shed decorative traffic when the link is congested, so important packets are not stuck behind cosmetic ones. The text below describes the `26.3/` directory (historical); `26.4/` differs only in compiling against unobfuscated Paper 26.4 internals and `api-version: '26.4'` — mechanics and config are identical.

Artifact: `26.4/dist/NetSlim-1.0.0-26.4.jar` (~31 KB, no shaded dependencies).

---

## The actual problem

Minecraft Java uses TCP. Bytes are not lost on the wire; they are retransmitted. What players call "lag" on a bad link is usually **queueing**:

1. The server emits many small packets per tick: particles, sounds, block updates, entity metadata, animations.
2. When bandwidth drops or RTT spikes, the Netty outbound buffer and the kernel send buffer start to fill.
3. The queue is FIFO. Chunk, container and teleport packets end up behind cosmetic traffic.
4. The player sees delayed interactions, blocks that update seconds late, containers that take a moment to open.

NetSlim does not try to make TCP lossless (it already is). It tries to **keep the queue free of non-essential packets**:

- coalesce what can be coalesced;
- trim what can be trimmed by distance/count;
- when the queue is under pressure, drop decorative packets first so critical packets go out immediately.

---

## Four layers

### 1. Lossless coalescing (on by default)

Redundant updates to the same target within one tick are merged into the final state. No information is lost; worst-case delay is one tick (50 ms at 20 TPS).

| Packet | Strategy | Delay |
| --- | --- | --- |
| `ClientboundBlockUpdatePacket` | dedupe by position, keep last state | ≤ 1 tick |
| `ClientboundSectionBlocksUpdatePacket` | unpack to per-pos, repack by 16³ section | ≤ 1 tick |
| `ClientboundBlockEntityDataPacket` | keep last NBT per position | ≤ 1 tick |
| `ClientboundSetEntityDataPacket` | merge by `DataValue.id`, keep all fields | ≤ 1 tick |
| `ClientboundAnimatePacket` | dedupe swing (action 0) per entity/tick | ≤ 1 tick |
| `ClientboundSwingAnimationPacket` | dedupe by `(entityId, hand)` | ≤ 1 tick |

Notes:

- Block changes are **repacked** into `ClientboundSectionBlocksUpdatePacket`. An explosion that changes 200 blocks may produce a handful of section packets instead of hundreds of single-block packets.
- Entity metadata is merged per field id, not "keep the last packet", so fields are never lost.
- A swing animation lasts 6 ticks; repeating it in the same tick has no visual effect, so deduping is invisible.
- When a critical packet arrives, the pending coalescing buffer is flushed first, preserving state ordering.

### 2. Distance / count trimming (conservative defaults)

| Packet | Default | Notes |
| --- | --- | --- |
| Particles | drop beyond 32 blocks | `alwaysShow` / `overrideLimiter` particles are always kept |
| Particle count | unlimited | `max-count` can rewrite oversized packets |
| World events | drop non-global beyond 48 blocks | chests, doors, note blocks; `isGlobalEvent()` is always kept |
| Sounds | disabled | sound is used for positional awareness; enable only when bandwidth is tight |

Particles beyond 32 blocks are usually a few pixels on screen. Non-global world events beyond 48 blocks (distant chest animations, note blocks) are barely perceptible.

### 3. Backpressure-aware shedding (the core)

On every write, the handler checks the Netty queue:

- `channel.isWritable() == false`: the outbound buffer is above the high-water mark (64 KiB by default);
- `channel.bytesBeforeUnwritable()`: bytes left before the high-water mark.

| Level | Trigger | Shed |
| --- | --- | --- |
| 0 | normal | distance trimming only |
| 1 | remaining < `warn-bytes` (16 KiB) | particles (except protected) |
| 2 | not writable | particles, sounds, non-global world events, distant swings/animations |
| 3 | sustained congestion + `allow-level-3: true` | also time updates |

Upgrades are immediate. Downgrades require `recover-ticks` (40 ticks = 2 s by default) of healthy conditions to avoid flapping.

**This is what keeps critical-packet latency from growing on a bad link**: decorative packets are dropped instead of being queued in front of teleports and container updates.

### 4. Critical packets are never touched

These are never coalesced, trimmed or delayed. Any packet not explicitly classified also falls back to this safe path:

- chunks and light: `LevelChunkWithLight`, `LightUpdate`, `ForgetLevelChunk`
- containers and items: `ContainerSetContent`, `ContainerSetSlot`, `ContainerSetData`, `SetCursorItem`, `SetPlayerInventory`
- player state: `SetHealth`, `SetExperience`, `PlayerPosition`, `Respawn`, `GameEvent`
- entity lifecycle: `AddEntity`, `RemoveEntities`, `SetPassengers`, `SetEquipment`, `UpdateAttributes`
- chat and UI: `SystemChat`, `PlayerChat`, `OpenScreen`, `BossEvent`, `TabList`, scoreboard
- protocol: `BundlePacket`, `KeepAlive`, `Ping`, `Disconnect`, `StartConfiguration`
- movement: `MoveEntity`, `EntityPositionSync`, `TeleportEntity`, `RotateHead`

`BundlePacket` is passed through as a unit; its inner packets do not participate in coalescing or trimming.

---

## What it deliberately does not do

- **No inbound handling.** Movement, attack and interaction packets are untouched.
- **No chunk/light trimming.** That is `LeafViewSender`'s domain (1.21.11, frozen).
- **No bundle unpacking.**
- **No container/health/teleport/chat/scoreboard filtering.**
- **26.3 only.** NMS-bound; recompile after a server update.

---

## Install

1. Drop `dist/NetSlim-1.0.0-26.3.jar` into `plugins/`.
2. Start the server; `plugins/NetSlim/config.yml` is generated.
3. Run `/netslim status` after players join.

No ProtocolLib or other dependency.

---

## Commands

| Command | Purpose |
| --- | --- |
| `/netslim status` | global summary + top 10 players |
| `/netslim player <name>` | per-player pressure, queue headroom, per-kind counters |
| `/netslim reset` | reset counters |
| `/netslim reload` | reload `config.yml` |
| `/netslim debug [on\|off]` | pipeline/pressure debug logging |

Alias `/ns`, permission `netslim.admin` (op). Counters are cumulative, not per-second.

---

## Configuration

| Key | Default | Effect |
| --- | --- | --- |
| `enabled` | `true` | master switch |
| `coalesce.block-updates` | `true` | block update coalescing (largest win) |
| `coalesce.block-entity-data` | `true` | block entity NBT coalescing |
| `coalesce.entity-data` | `true` | entity metadata merge by field |
| `coalesce.animate` | `true` | swing/animation dedupe |
| `trim.particles.enabled` | `true` | particle distance trimming |
| `trim.particles.max-distance` | `32.0` | particle radius (blocks) |
| `trim.particles.max-count` | `0` | per-packet particle cap, 0 = off |
| `trim.particles.keep-always-show` | `true` | keep `alwaysShow` / `overrideLimiter` |
| `trim.sounds.enabled` | `false` | sound distance trimming |
| `trim.sounds.max-distance` | `48.0` | sound radius |
| `trim.sounds.max-volume` | `1.0` | louder sources are never trimmed |
| `trim.world-events.enabled` | `true` | non-global world event trimming |
| `trim.world-events.max-distance` | `48.0` | world event radius |
| `pressure.enabled` | `true` | backpressure shedding |
| `pressure.warn-bytes` | `16384` | enter level 1 below this headroom |
| `pressure.recover-ticks` | `40` | healthy ticks required to downgrade |
| `pressure.allow-level-3` | `false` | allow time-update shedding |
| `throttle.time-update-interval` | `0` | minimum time-update interval in ticks |
| `stats.log-interval-seconds` | `0` | console summary interval |

Defaults are chosen to be effectively imperceptible: coalescing is lossless, particle/world-event radii are beyond normal perception, sounds are untouched, and the 26.3 clock packet is left alone.

---

## Expected impact

Estimates only; measure on the target server:

| Scenario | Outbound packet change |
| --- | --- |
| normal survival | ~5–15% fewer packets |
| explosions / mass placement / redstone | block packets can drop by an order of magnitude |
| high-frequency entity metadata | that class can drop by 50%+ |
| congested link | much shorter critical-packet queue (the main value) |

NetSlim does not dramatically reduce serialization CPU; the benefit is bandwidth and latency stability.

---

## Limitations

- Coalesced block/entity packets are delayed by up to one tick; at low TPS this scales with the tick duration.
- `BundlePacket` inner packets are not processed.
- Client mods, replay tools or anticheat systems that depend on exact per-packet ordering may observe jumps. Vanilla clients are unaffected.
- Coexists with other pipeline handlers (LeafViewSender, ProtocolLib) but does not coordinate duplicate trimming.
- 26.3 only; requires recompilation after a server update.
- No live player packet/latency comparison has been performed yet; current verification covers server load and offline assertions.

---

## Verification

- `javac --release 25` against Purpur 26.3 NMS + Paper API 26.3: zero errors.
- `tests/run-tests.ps1`: **189 offline assertions pass**.
  - classification coverage across 127 top-level `Clientbound*` packets;
  - critical whitelist (chunks, containers, health, teleport, chat, movement);
  - section grouping and last-state wins;
  - pressure ladder 0–3;
  - default configuration values.
- Real server smoke test: Purpur 26.3-2659 loads the plugin, `/netslim status` executes, clean shutdown, no exceptions (`tests/smoke-log.txt`).
- **Not done**: live player packet/latency comparison.

---

## Build

JDK 25 required (`C:\Program Files\Java\jdk-25`, override with `NETSLIM_JDK`).

```powershell
powershell -ExecutionPolicy Bypass -File build.ps1
powershell -ExecutionPolicy Bypass -File tests\run-tests.ps1
```

Compile-only dependencies live in `lib/` and are not bundled:

- `lib/compile/`: Paper API 26.3, Adventure 5.2.0, Netty 4.2.7, fastutil 8.5.18, snakeyaml, guava
- `lib/server/purpur-26.3-nms.jar`: Purpur 26.3 NMS (compile only)

## License

MIT
