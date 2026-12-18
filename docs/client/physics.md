### 1. 中心格火焰时长：原版 270ms，模拟器一刀切 570ms
- **原版 `CA.exe`**：在 `sub_564622` 中，水泡**中心格**调用 `sub_46CE44(..., power - 1, 0, ...)`，使用的动作是 `Flame/Flame` 的 `00 FireC01` ~ `09 FireC10`。查 `ObjectTable.bin` 可见中心水花帧数随威力递增（每帧 30ms）：
    - 威力 1（`00 FireC01`，Dao 初始威力）：**9 帧 = 270ms**
    - 威力 2（`01 FireC02`）：**10 帧 = 300ms**
    - ……每 +1 威力加 1 帧，直到威力 ≥10（`FireC10`）：**18 帧 = 540ms**
    - 只有**四向延伸的水柱臂格**（`sub_56371B`，`FireL/U/R/D01..10`）才是 **19 帧 = 570ms**（且第 $k$ 步臂格带 `startFrame = -(k-1)` 的逐格传播延迟）。
- **模拟器 `SimBoard`**：`SimConfig.flameWindowMs` 固定为 `570L`，`SimBoard.commitExplosionWave` 把**中心格与四向臂格统一写死成了 `nowMs + 570ms`**。威力 1 时中心格比原版多烧了整整 **300ms**。

### 2. 箱子被炸后的通行时机：原版等破坏动画播完才解锁
- 爆炸当帧，`CGOTileFixedBox::Damage`（`sub_476F31`）和 `CGOTileMovableBox`（`sub_47739B`）只调用 `sub_5608CF(_, 0)` 清掉**挡火标志**，把箱子切到 `state = 0`（`Broken` 破坏动画），**此时并未调用 `sub_5606C6` 清除格子碰撞计数**。
- 角色移动碰撞（`sub_56133D` → `sub_560803`）查的正是这张碰撞计数表，因此箱子播放破坏动画期间角色依然被挡在箱子格外面。
- 直到 `CGOTileFixedBox::Update`（`sub_476E27`）或 `CGOTileMovableBox::Update`（`sub_4770DE`）等到 `Broken` 动画播完（返回值 `== 2`），才调用 `sub_5606C6` 解除通行阻挡。
- `ObjectTable.bin` 中常见箱子 `Broken`（action 0）时长集中在 **7 ~ 15 帧（210ms ~ 450ms）**（如 `Tile00_Box/BoxGray` 7 帧 = 210ms、`Tile01_Box/Box00` 13 帧 = 390ms、`Tile00_Box/BoxOrange/Red` 15 帧 = 450ms）。