# NetSlim

- `26.4/` —— 当前维护的源码与构建（**Paper/Purpur 26.4**，`api-version: '26.4'`，Java 25），产物 `26.4/dist/NetSlim-1.0.0-26.4.jar`。编译依赖 Paper 26.4 未混淆服务端内部类。
- `26.3/` —— 26.3 构建，保留作历史记录，不再更新。

---

面向 Paper/Purpur 的下行包优化插件：把同一 tick 内冗余的更新合并，并在链路拥塞时优先丢弃装饰性流量，让关键包不被堵在队列里。以下正文针对 `26.3/` 目录（历史版本）；`26.4/` 的差异仅在于编译依赖换成了 Paper 26.4 未混淆内部类、`api-version: '26.4'`，机制与配置完全一致。

产物：`26.4/dist/NetSlim-1.0.0-26.4.jar`（约 31 KB，不 shade 任何依赖）。

---

## 先说清楚“丢包”这件事

Minecraft Java 版使用 TCP。物理链路上不会凭空丢数据，没收到的东西会重传。玩家感受到的“网络差”通常不是丢包，而是**排队**：

1. 服务端每 tick 产生大量小包：粒子、声音、方块更新、实体元数据、动画……
2. 带宽不足或 RTT 抖动时，Netty 出站缓冲和内核发送缓冲开始堆积。
3. 队列是 FIFO，真正重要的包（区块、容器、传送）被排在一堆装饰性包后面。
4. 玩家看到的是“操作延迟”“方块半天才更新”“箱子打开要等”。

NetSlim 的目标不是让 TCP 不丢包（它本来就不丢），而是**让队列里尽量只剩重要包**：

- 能合并的合并，直接减少包数；
- 能裁剪的按距离/数量裁掉；
- 队列吃紧时按优先级主动丢弃装饰性包，关键包永远优先且不被延迟。

---

## 四层机制

### 1. 无损合并（默认开启）

同一 tick 内对同一目标的重复更新合并成一个最终状态，信息不丢失，最多延迟 1 tick（正常 50 ms）。

| 包 | 做法 | 延迟 |
| --- | --- | --- |
| `ClientboundBlockUpdatePacket` | 按坐标去重，保留最后状态 | ≤ 1 tick |
| `ClientboundSectionBlocksUpdatePacket` | 拆成 per-pos，与单方块更新一起按 16³ 区段重新打包 | ≤ 1 tick |
| `ClientboundBlockEntityDataPacket` | 按坐标只保留最后一份 NBT | ≤ 1 tick |
| `ClientboundSetEntityDataPacket` | 按 `DataValue.id` 合并，不同字段全部保留 | ≤ 1 tick |
| `ClientboundAnimatePacket` | 同实体同 tick 的挥手（action 0）去重 | ≤ 1 tick |
| `ClientboundSwingAnimationPacket` | 按 `(entityId, hand)` 去重 | ≤ 1 tick |

关键细节：

- 方块合并会**重建** `ClientboundSectionBlocksUpdatePacket`。一个爆炸破坏 200 个方块原本可能产生上百个单方块包，现在按区段压成几个包。
- 实体数据按字段 id 覆盖，不是“只留最后一个包”，不会丢字段。
- 挥手动画本身持续 6 tick，同一 tick 重复触发本来就不会叠加，去重不改变观感。
- 遇到关键包时先 flush 合并缓存，再发关键包，保证状态顺序不颠倒。

### 2. 距离 / 数量裁剪（默认温和）

| 包 | 默认 | 说明 |
| --- | --- | --- |
| 粒子 | 32 格外丢弃 | `alwaysShow` / `overrideLimiter` 的粒子永远保留 |
| 粒子数量 | 不限制 | `max-count` 可把超大粒子包改写成较小的 count |
| 世界事件 | 48 格外的非全局事件丢弃 | 箱子、门、音符盒等；`isGlobalEvent()` 永远保留 |
| 声音 | 默认关闭 | 声音影响听声辨位，只在带宽确实紧张时建议开启 |

32 格外的粒子在客户端屏幕上通常只剩几个像素；48 格外的非全局世界事件（远处箱子开合动画、音符盒）几乎不可感知。这两项是“低感知成本”的默认项。

### 3. 背压感知降级（核心）

出站 handler 每次写包时读取 Netty 队列水位：

- `channel.isWritable()` 为 false：队列已超过高水位（默认 64 KiB）；
- `channel.bytesBeforeUnwritable()`：距离高水位还剩多少字节。

| 等级 | 触发 | 丢弃范围 |
| --- | --- | --- |
| 0 | 正常 | 不额外丢弃，只做距离裁剪 |
| 1 | 剩余空间 < `warn-bytes`（默认 16 KiB） | 粒子（受保护的除外） |
| 2 | 队列已不可写 | 粒子、声音、非全局世界事件、远处挥手/动画 |
| 3 | 队列持续不可写且 `allow-level-3: true` | 再加时间同步包 |

升级立即生效；降级需要连续 `recover-ticks`（默认 40 tick = 2 秒）满足条件，避免抖动。

**这一层是“网络特别差时关键包延迟不增加”的真正来源**：队列快满时先把装饰性包扔掉，而不是让它们排在传送/容器包前面。

### 4. 关键包绝对优先

以下包**永不合并、永不裁剪、永不延迟**（不在代码里明确分类的包默认也走这条路径）：

- 区块与光照：`ClientboundLevelChunkWithLightPacket`、`ClientboundLightUpdatePacket`、`ClientboundForgetLevelChunkPacket`
- 容器与物品：`ContainerSetContent`、`ContainerSetSlot`、`ContainerSetData`、`SetCursorItem`、`SetPlayerInventory`
- 自身状态：`SetHealth`、`SetExperience`、`PlayerPosition`、`Respawn`、`GameEvent`
- 实体生命周期：`AddEntity`、`RemoveEntities`、`SetPassengers`、`SetEquipment`、`UpdateAttributes`
- 聊天与界面：`SystemChat`、`PlayerChat`、`OpenScreen`、`BossEvent`、`TabList`、计分板
- 协议控制：`BundlePacket`、`KeepAlive`、`Ping`、`Disconnect`、`StartConfiguration`
- 移动：`MoveEntity`、`EntityPositionSync`、`TeleportEntity`、`RotateHead`

`BundlePacket` 整体放行，不拆内部原子性；代价是 bundle 内部的包不参与合并/裁剪。

---

## 明确不做的事

- **不处理玩家上行包**。移动、攻击、交互包保持原样；降频上行会直接影响判定。
- **不裁剪区块/光照**。那是 `LeafViewSender` 的领域（1.21.11，已冻结），NetSlim 不做重叠功能。
- **不拆 bundle**。
- **不碰容器、生命、传送、聊天、计分板**。
- **不是 1.12.2 / 1.21.11 插件**。只针对 26.3 编译，服务端升级需要重编。

---

## 安装

1. 把 `dist/NetSlim-1.0.0-26.3.jar` 放进服务端 `plugins/`。
2. 启动服务端，生成 `plugins/NetSlim/config.yml`。
3. 玩家进服后执行 `/netslim status` 观察。

无任何前置依赖，不需要 ProtocolLib。

---

## 指令

| 指令 | 作用 |
| --- | --- |
| `/netslim status` | 全局概况 + 前 10 名玩家 |
| `/netslim player <名字>` | 单玩家压力等级、队列余量、各类包计数 |
| `/netslim reset` | 清零统计 |
| `/netslim reload` | 重载 `config.yml` |
| `/netslim debug [on\|off]` | 打印管道注入、压力变化等调试信息 |

别名 `/ns`，权限 `netslim.admin`（默认 op）。

`status` 里的数字是**累计值**，不是每秒速率；需要速率时先 `reset` 再隔一段时间看差值。

---

## 配置

`plugins/NetSlim/config.yml` 每项都有注释，这里只列默认值与影响：

| 键 | 默认 | 影响 |
| --- | --- | --- |
| `enabled` | `true` | 总开关；关闭后所有包原样放行 |
| `coalesce.block-updates` | `true` | 方块更新合并，收益最大的一项 |
| `coalesce.block-entity-data` | `true` | 方块实体 NBT 合并 |
| `coalesce.entity-data` | `true` | 实体元数据按字段合并 |
| `coalesce.animate` | `true` | 挥手/挥手动画去重 |
| `trim.particles.enabled` | `true` | 粒子距离裁剪 |
| `trim.particles.max-distance` | `32.0` | 粒子裁剪半径（格） |
| `trim.particles.max-count` | `0` | 单包粒子数量上限，0 = 不改写 |
| `trim.particles.keep-always-show` | `true` | 保留 `alwaysShow` / `overrideLimiter` |
| `trim.sounds.enabled` | `false` | 声音距离裁剪 |
| `trim.sounds.max-distance` | `48.0` | 声音裁剪半径 |
| `trim.sounds.max-volume` | `1.0` | 大于该音量的声源不裁剪 |
| `trim.world-events.enabled` | `true` | 非全局世界事件裁剪 |
| `trim.world-events.max-distance` | `48.0` | 世界事件裁剪半径 |
| `pressure.enabled` | `true` | 背压降级总开关 |
| `pressure.warn-bytes` | `16384` | 剩余可写空间低于此值进入 1 级 |
| `pressure.recover-ticks` | `40` | 降级所需的连续健康 tick |
| `pressure.allow-level-3` | `false` | 是否允许丢时间同步包 |
| `throttle.time-update-interval` | `0` | 时间包最小间隔（tick），0 = 不动 |
| `stats.log-interval-seconds` | `0` | 控制台汇总间隔，0 = 关闭 |

---

## 默认值为什么这样选

默认配置的目标是**几乎不可能被玩家感知**：

- 合并全部开启：只改变包的数量，不改变最终状态。
- 粒子 32 格：客户端粒子渲染本身有距离限制，32 格外基本不可见。
- 世界事件 48 格：远处箱子/门动画与音符盒几乎听不到也看不到。
- 声音默认关闭：避免影响听声辨位。
- 时间包不动：26.3 换了世界时钟系统，没有足够证据前不碰。
- 3 级压力关闭：时间同步属于“宁可多占一点带宽”的类别。

想更激进再逐项打开，不建议一次性全开。

---

## 调参建议

**带宽紧张（移动网络、跨国链路）**

```yaml
trim:
  particles:
    max-distance: 24.0
  sounds:
    enabled: true
    max-distance: 40.0
pressure:
  warn-bytes: 32768
  recover-ticks: 60
```

**爆炸 / 大规模红石 / 批量建造服**

保持 `coalesce.block-updates: true` 即可；这是收益最大的场景，不需要改其它项。

**高频实体元数据（插件每 tick 改显示名、血量、坐骑）**

保持 `coalesce.entity-data: true`；如果单个实体每 tick 更新很多字段，收益会非常明显。

**网络抖动大、TPS 偶尔掉**

把 `pressure.warn-bytes` 调大（更早进入 1 级），`recover-ticks` 调大（更晚恢复），避免在抖动边缘反复切换。

---

## 预期收益

以下为**估算**，实际取决于服务器玩法与插件组合，建议在目标服实测：

| 场景 | 下行包数变化 |
| --- | --- |
| 普通生存服 | 减少约 5–15%（粒子/世界事件裁剪 + 方块合并） |
| 爆炸、批量放置、红石机器 | 方块包可减少一个数量级 |
| 高频实体元数据 | 该类包可减少 50% 以上 |
| 链路拥塞时 | 关键包排队长度明显下降（主要价值） |

NetSlim 不会降低服务端序列化 CPU 的绝对值太多（合并本身有成本），主要收益在**带宽与延迟稳定性**。

---

## 边界与已知限制

- **合并延迟**：方块/实体数据包最多延迟 1 tick。TPS 低于 20 时按实际 tick 时长成比例增加。
- **bundle 内部**：`ClientboundBundlePacket` 整体放行，内部包不参与合并/裁剪。
- **客户端 mod / 回放 / 反作弊**：如果它们依赖逐条包序列或逐帧方块更新，合并可能让它们看到跳变。原版客户端无影响。
- **与其它包拦截插件共存**：LeafViewSender、ProtocolLib 等也在 pipeline 上挂 handler 时，注意重复裁剪与顺序；NetSlim 只按自己的分类处理，不会移除别人的 handler。
- **26.3 专用**：直接引用 NMS 包类，服务端升级后需要重新编译。
- **未做真机包级对比**：当前验证到“服务端加载 + 逻辑断言”，真实玩家进服后的包量对比需要在测试服完成。

---

## 与 LeafViewSender 的关系

| | LeafViewSender | NetSlim |
| --- | --- | --- |
| 目标 | 砍掉视野外的地形/粒子下行流量 | 合并冗余更新 + 拥塞时保护关键包 |
| 版本 | 1.21.11（已冻结） | 26.3 |
| 区块处理 | 丢弃视野外区块并补发 | 不碰区块 |
| 粒子 | 按视野/距离裁剪 | 按距离裁剪（无视野判断） |
| 网络差时 | 无背压感知 | 按队列水位分级丢弃 |

两者功能不重叠，但都处理粒子。如果将来把 LeafViewSender 迁到 26.3，建议只保留其中一处粒子裁剪，避免重复计算。

---

## 验证状态

- `javac --release 25` 对 Purpur 26.3 NMS + Paper API 26.3 零错误。
- `tests/run-tests.ps1`：**189 项离线断言全部通过**。
  - 127 个顶级 `Clientbound*` 包分类覆盖；
  - 关键包白名单（区块/容器/生命/传送/聊天/移动等）；
  - 区段分组与最后状态覆盖；
  - 压力阶梯（0–3 级）；
  - 默认配置值。
- 真实服务端冒烟：Purpur 26.3-2659 加载成功、`/netslim status` 可执行、正常卸载，无异常（日志见 `tests/smoke-log.txt`）。
- **未做**：真实玩家进服后的包量/延迟对比。建议上线前在测试服让 2–3 名玩家跑一段时间，观察 `/netslim status` 的 `合并 / 裁剪 / 压力丢弃` 比例。

---

## 构建

需要 JDK 25（`C:\Program Files\Java\jdk-25`，可用 `NETSLIM_JDK` 覆盖）。

```powershell
powershell -ExecutionPolicy Bypass -File build.ps1
powershell -ExecutionPolicy Bypass -File tests\run-tests.ps1
```

编译依赖放在 `lib/`，**不会**打进产物：

- `lib/compile/`：Paper API 26.3、Adventure 5.2.0、Netty 4.2.7、fastutil 8.5.18、snakeyaml、guava
- `lib/server/purpur-26.3-nms.jar`：Purpur 26.3 服务端 NMS（仅编译）

产物：`dist/NetSlim-1.0.0-26.3.jar`。

---

## 目录结构

```
NetSlim/
  src/com/netslim/
    NetSlimPlugin.java      插件入口、tick、管道注入
    Outbound.java           出站过滤器（分类/压力/裁剪/合并）
    PlayerNet.java          每玩家状态、缓存、计数
    SectionGrouper.java     方块变化按区段分组
    PacketKind.java         包分类与压力阶梯（纯逻辑，可离线测试）
    Settings.java           不可变配置快照
    CommandHandler.java     /netslim
    PlayerListener.java     join/quit
  resources/
    plugin.yml
    config.yml
  tests/
    NetSlimTests.java       离线断言
    run-tests.ps1
    smoke-log.txt           真实服务端加载记录
  build.ps1
```

## License

MIT
