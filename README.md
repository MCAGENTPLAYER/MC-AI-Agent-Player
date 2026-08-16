# AI Bot Mod (Minecraft 1.20.1 / Forge)

Minecraft AI 玩家的 Forge Mod：AI 通过一套"驾驶工具"控制**真实玩家**在游戏里活动（寻路、挖矿、合成、种田、建家），并连接本地 AI 后端（WebSocket 协议）。

## 架构

```
AI 后端（私有） ──WebSocket──▶ 本 Mod（RemoteAIProvider）
                                    │
                    执行动作（executeServerAction）
                                    │
              ┌──────────────┬──────┴─────────┐
              ▼              ▼                ▼
        玩家驱动工具     移动系统          记忆/状态
    (drive_* 系列)   (LocalWalker+      (领地/家/农田/
                     Baritone)          方块库)
```

- **玩家驱动（"帽子"架构）**：AI 是"戴在玩家头上的大脑"，所有动作都作用于真实玩家（服务端 ServerPlayer）。旧版独立的 Bot 实体代码（`entity/`）保留在仓库但**默认不生成、不参与**，仅作历史参考。
- **移动**：`LocalWalker`（BFS 寻路 + 输入注入步进器，≤12 格）优先，远途回退 `Baritone`。
- **建造**：算法建房（7×7×5）、农田（中心水+锄地）、21×21 基地系统（9 格，4/5/6 道路区禁建）、3D 清场（含地形高低）。

## 构建

依赖：JDK 17+、Minecraft 1.20.1 Forge、Baritone（运行时可选，未装则回退本地移动）。

```bash
./gradlew.bat jar
```

产物：`build/libs/ai_bot-1.0.4.jar` → 放入 `.minecraft/mods/`。

## 后端协议（WebSocket）

默认连接 `ws://127.0.0.1:8091/ws`（`Config.java` 可改）。

**动作下发**（后端 → Mod）：
```json
{"type": "chat", "reply": "...", "actions": [{"type": "drive_goto", "params": {"x": 100, "y": 64, "z": -20}, "action_id": "act_xxx"}]}
```

**状态上报**（Mod → 后端，周期）：
```json
{"type": "state_update", "game_state": {"connected": true, "x": ..., "health": ..., "inventory": [...]}}
```

**动作结果回传**（Mod → 后端）：
```json
{"type": "action_result", "action_id": "act_xxx", "status": "success", "result": {"message": "..."}}
```

## 工具清单（AI 视角）

| 类别 | 工具 |
|---|---|
| 状态 | `look`（万能查询）、`scan_environment` |
| 移动 | `drive_goto`、`drive_stop` |
| 生存 | `drive_mine`、`drive_craft`、`drive_smelt`、`drive_farm`、`drive_eat`、`drive_sleep`、`drive_store`、`drive_take`、`drive_place`、`drive_hunt` |
| 建造 | `drive_base_set`（选基地）、`drive_build`（home/farm+区号）、`drive_territory_restore`、`territory_info`、`territory_level`、`home_info` |
| 记忆 | `coord_save`、`coord_list`、`block_list`、`lookup_item` |

## License

MIT
