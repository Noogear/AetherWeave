# AetherWeave 2.0 —— 以太织机 (The Aether Loom) 速查手册

> 适用于 Paper / Folia 26.3 原版增强生存与空岛生态（零高频红石监听、零 Q 键劫持、原生兼容 CraftEngine 与 CustomNameplates）。

---

## 1. 核心体系总览

| 模块 | 内容 |
| :--- | :--- |
| **7 条织脉 + 共鸣图鉴** | 战斗法则 4 条：`kinetic`（锋势）、`conduit`（灵纹）、`chronos`（时空）、`sanguine`（蚀血）；生存空岛 3 条：`verdant`（丰饶）、`architect`（匠构）、`arcanum`（秘典）；外加 `codex`（15 项跨织脉共鸣） |
| **49 个机制核心技能** | 每条织脉精雕 7 个核心机制技能，完全移除“+3% 暴击”数值凑数项、地下矿洞废技与高频红石技能 |
| **5×7 空间织机矩阵** | 随总等级渐进解锁：Lv.1 开放中心 `3×3` → Lv.10 开放 `5×5` → Lv.25 解锁全盘 `5×7` |
| **特殊锚点格** | 青色 **枢纽格 `(2,2)` / `(2,4)`**：放符文覆盖范围 `+1 格`；橙色 **过载角格**（四角 8 格）：威力 `+20%`（负载 `+1`） |
| **36 枚空间符文 + 5 枚有向连携桥** | 支持 `CROSS` / `DIAGONAL` / `ROW` / `COLUMN` / `RADIAL` / `LINE_2` 6 种空间导通拓扑；实体符文可自由交易，右键吸收并升阶至 **Lv.5**，满级溢出自动转为可交易的 **以太织丝 (`loomDust`)** |
| **15 项跨系共鸣** | 两条不同织脉达到 Lv.10 并在织机上相邻摆放或以连携桥连通，即自动激活跨系共鸣（零额外负载） |
| **15 条以太织造台配方** | 消耗原版/CraftEngine 材料 + 经验等级 + 以太织丝，在 `/weave forge` 锻造可交易的高阶/大师符文与连携桥 |

---

## 2. 极简操作流（零键位冲突）

1. **自动 / 场景自然触发类（约 60%）**：自动补种、潜行伐木/挖矿、以太电梯、自动搭桥、铁砧破限、全包修补、二段跳等无需任何绑定，摆上织机即生效。
2. **主动施法类（单一施法姿态）**：
   - 按 **`Shift + F`** 切换进入/退出 **施法姿态**（不改动原版物品栏任何物品）。
   - 姿态开启期间，按数字键 **`1 ~ 6`** 直接施放对应槽位的主动技能（自动填充你织机上的主动技能，也可在 `/weave bindings` 自定义排序）。
   - 支持在 `/weave loom` 左侧设置中开关 `Shift+F` 与“施法后自动退出姿态”。
   - 亦支持 `/weave cast <1-6|skill_id>` 与 Java API `AetherWeaveApi.castSkill(...)` 供 CraftEngine 自定义武器直接调用。
3. **打开织机**：输入 `/weave loom`，或**潜行右键**世界中的织布机（`LOOM`）或已配置的 CraftEngine 自定义方块（如 `ce:aether_loom`）。新手可直接使用织机右侧 **★ 一键推荐摆盘** 自动排布最优矩阵并点亮跨系共鸣。

---

## 3. 常用指令与权限

| 指令 | 说明 | 权限 |
| :--- | :--- | :--- |
| `/weave` / `/weave open [aspect]` | 打开以太法典总览或指定织脉技能树 | `aetherweave.use` |
| `/weave loom` | 打开 5×7 以太织机矩阵 | `aetherweave.use` |
| `/weave forge` | 打开以太织造台（锻造符文 / 提取实体以太织丝） | `aetherweave.use` |
| `/weave stance` | 切换施法姿态（等效于 `Shift + F`） | `aetherweave.use` |
| `/weave cast <1-6\|skill_id>` | 直接施放指定槽位或技能 | `aetherweave.use` |
| `/weave loadouts` / `/weave bindings` | 管理多套构筑配装 / 调整施法槽位顺序 | `aetherweave.use` |
| `/weave give-rune <player> <id> [amount]` | 发放可交易的实体符文或连携桥 | `aetherweave.admin` |
| `/weave give-dust <player> <amount>` | 发放可交易的实体以太织丝 | `aetherweave.admin` |
| `/weave reload` | 原子热重载全部技能、符文、连携桥、配方与菜单 | `aetherweave.admin` |

---

## 4. CraftEngine 与 CustomNameplates 接入指南

### 4.1 CraftEngine 自定义物品、方块与未来贴图界面

1. **自定义世界织机方块与以太织丝物品**（`config.yml`）：
   ```yaml
   loom:
     blocks:
       - LOOM
       - "ce:aether_loom"
     dust-item: "ce:aether_loom_dust"
   ```
2. **自定义符文/连携桥实体物品模板**（`augments/*.yml` 或 `conduits/*.yml`）：
   ```yaml
   item: "ce:rune_prism_splitter"
   ```
3. **自定义材质包界面（零改 Java）**：`menus/loom.yml` 与 `menus/forge.yml` 100% 为声明式 SparrowUI 布局，接入 CraftEngine 54 格负位移背景图时只需修改 `title` 的自定义字形占位符并将 `#` 替换为透明材质物品。
4. 热重载同步：已自动挂接 `AetherLib` 的 `CustomContentReloadBridge`，执行 CraftEngine 重载时自动同步刷新 AetherWeave 物品/方块缓存。

### 4.2 CustomNameplates ActionBar 接管兼容

在 `config.yml` 中配置：

```yaml
hud:
  # auto: 自动检测 CustomNameplates / BetterHUD 并切换非静默发包、关闭外部让位静默与闲置蓝条刷屏
  external-actionbar-manager: auto
  # actionbar | bossbar | external（推荐配合 CN 设为 bossbar 或 external）
  stance-display: external
```

供 CustomNameplates / TAB / BetterHUD 直接调用的 PlaceholderAPI 变量：

- 施法姿态：`%weave_stance_active%`（`true`/`false`）
- 施法槽位（`N` 为 `1..6`）：`%weave_slot_N_name%`、`%weave_slot_N_ready%`、`%weave_slot_N_cd%`、`%weave_slot_N_cd_pct%`
- 资源条：`%weave_mana%` / `%weave_mana_max%` / `%weave_mana_pct%`、`%weave_stamina%` / `%weave_stamina_max%` / `%weave_stamina_pct%`
- 织机状态：`%weave_resonance%`、`%weave_loom_dust%`、`%weave_inspiration%`、`%weave_recent_aspect%`、`%weave_recent_xp_pct%`
