# 指令手册 / Command Reference — Transport（船司泊特）

> 根指令：**`/Transport`**（唯一写法）。Brigadier 的 literal 区分大小写，`/transport`、`/TRANSPORT` 和大小写混写都是未知指令——这是刻意的，只注册一个根也让 tab 补全干净。
> 权限：**所有人** = 任何玩家；**GM** = 权限等级 2（`Permissions.COMMANDS_GAMEMASTER`）；**航线编辑员** = GM **或** 在 `/Transport editor` 名单里的玩家（只看航线，不能动港口/矿车/配置）。
> 控制台 / RCON 可用；`port create` 没有玩家执行者时，锚点取命令源自身位置。
> 本文用中文书写，但**游戏内输出会跟随客户端语言**：英 / 中 / 法 / 俄 / 西 / 葡（巴西）六种。
> `id` 必须 ASCII；`名称` 是**最后一个参数**、贪婪字符串，**支持中文与空格**。
> 版本保护（0.23.59 起，当前协议 13）：进服时客户端/服务端互报版本；旧客户端连新服务端、新客户端连旧服务端、或版本/协议不一致都会直接断开并显示双方版本。原版客户端（没装 Transport）仍可正常进服并用全部指令；未装客户端模组时，动作栏提示由服务端按玩家语言扁平化发送，不会出现 `transport.*` 原始键。同一玩家 5 秒内最多收到一次「附近没有线路 / 没有铁轨」提示（命令补全不再刷屏）。

---

## 0. 权限分级总表

三级：**所有人**（无要求）→ **GM**（权限等级 2）→ **管理员**（权限等级 3）。
控制台/RCON 视为最高权限，全部可执行。

| 权限 | 等级 | 指令 | 说明 |
|---|---|---|---|
| 所有人 | 0 | `/Transport help`、`/Transport help player\|build\|system` | 分层指令帮助（根页/分类页；`build` 下再分 port/route/airport/rail/drawing） |
| 所有人 | 0 | `/Transport list`（或直接 `/Transport`） | 列港口 |
| 所有人 | 0 | `/Transport info <id>` | 港口详情 |
| 所有人 | 0 | `/Transport nav <id>` | 设航线 |
| 所有人 | 0 | `/Transport stop` | 取消航线 / 结束自动航行 |
| 所有人 | 0 | `/Transport autopilot [on\|off]` | 接管 / 交还舵盘 |
| GM | 2 | `/Transport port create …` | 建港（两种写法） |
| GM | 2 | `/Transport port setpos …` | 改范围 |
| GM | 2 | `/Transport port rename …` | 改名 |
| GM | 2 | `/Transport port delete <id>` | 删港 |
| GM | 2 | `/Transport minecart [倍率]` | 矿车速度上限倍率 |
| GM | 2 | `/Transport editor add\|remove\|list <玩家>` | 维护**航线编辑员**名单 |
| 航线编辑员 | GM 或名单 | `/Transport route start\|stop\|mark\|relay\|relaydelete\|delete` | 录制 / 维护航线 |
| 航线编辑员 | GM 或名单 | `/Transport route endpoints <id> <航点> <航点>` | 把已录路段绑到航点 |
| 航线编辑员 | GM 或名单 | `/Transport waypoint create\|delete\|rename\|link\|unlink\|migrate` | 航点节点与港口接入 |
| 所有人 | 0 | `/Transport waypoint list\|info <id>` | 查看航点 |
| 管理员 | 3 | `/Transport reload` | 重载配置文件 |
| 管理员 | 3 | `/Transport debug` | 运行状态诊断 |
| 管理员 | 3 | `/Transport chunktest` | 预加载自检 |
| 管理员 | 3 | `/Transport chunkcheck` | 预加载自检复核 |

设计理由：改港口数据、改矿车倍率属于**玩法管理**（GM 即可）；重载配置、诊断与自检会读文件 / 打日志 / 触碰区块加载，归到**服务器维护**（管理员），避免值班 GM 误操作。

> 实现：`TransportCommand` 里三个谓词 `GM` = `Permissions.COMMANDS_GAMEMASTER`、`ADMIN` = `Permissions.COMMANDS_ADMIN`、`ROUTE_EDITOR` = GM 或 `RouteEditors.canEdit(...)`（名单存在存档 `transport:editors` 里，`/Transport editor add` 需要玩家在线）。

---

## 1. 帮助

| 指令 | 作用 |
|---|---|
分层帮助（0.23.62 起）：

| 指令 | 作用 |
|---|---|
| `/Transport help`（或直接 `/Transport`） | 根页：用法 + `help player` / `help build` / `help system` 三分类与提示 |
| `/Transport help player` | 玩家指令：出行、铁路导航与查询 |
| `/Transport help build` | 建造（GM）总览：港口、航线、机场、铁路与画线 |
| `/Transport help build port` / `route` / `airport` / `rail` / `drawing` | 对应子系统分页 |
| `/Transport help system` | 系统：版本、指南、刷新与调试 |

帮助行中的参数占位符（`<站名>`/`[线路]`/`[半径]` 等，0.23.65 起）随玩家/控制台语言显示，六语言各有 `transport.help3.arg_*` 键；指令字面量本身保持不变。

### 铁路短指令（日常只用这些，位于 `/Transport method rail`）

| 指令 | 作用 | 权限 |
|---|---|---|
| `/Transport method rail` | 列出短指令 | 所有人 |
| `/Transport method rail create [名称]` | **自由延长**：沿与脚下连通的整条轨道扫到底（不限半径、不限次数），已属于某条线就更新它 | 单线上限 **131072 点**；支持 `create <半径>` 手动限制范围 |
| `/Transport method rail station <站名…>` | 把脚下位置设成站点（自动找最近线路） | GM |
| `/Transport method rail go <站名…>` | 坐上车选目的站（沿途不停） | 所有人 |
| `/Transport method rail stop` | 取消目的站 | 所有人 |
| `/Transport method rail here [线路]` | 文字导航（距离/方位/下一站） | 所有人 |
| `/Transport method rail list` | 列出线路 | GM |
| `/Transport method rail lock` / `unlock` | 锁存/解锁最近的线路 | GM |
| `/Transport method rail on` / `off` | 自动驾驶开关 | 所有人 |
| `/Transport method rail map [列x行] [线路]` | **取得线路图地图画（命令方式）**：当前维度全部线路（或指定线路）画成已锁定的原版地图（浅色白底黑字线路图风格，含图例/线路名/统一大小藏青粗环空心底/换乘站交叠圆环+线路色方块图标/站名），放进物品展示框即可挂到墙上。`[列x行]` 可选（如 `2x2`、`3x2`），每边 1~10 格，生成的多张地图按顺序放进相邻展示框即可拼成一面墙。图例只保留**颜色 + 线路名**且只列框选范围内线路；每格地图不再写自定义名称；取下/破坏任一展示框会按分组**一次清空整组地图**并恢复其余展示框可见。**客户端界面方式（推荐）**：V 键线路图点「取得地图画」→ 左键点墙面两个对角（确定展示框墙大小）→ 拖动/缩放选择显示范围 → 客户端渲染中文站名后上传，服务端把地图装进带定位数据的**包裹**；预先在墙上摆好空展示框，对**左上角展示框**使用包裹即可一次铺满整面墙（类似 Image2Map） | 所有人 |

> 长路径 `/Transport drawing railline …` 完整保留（`update`/`color`/`bind`/`merge`/`alias` 等仍在那里），短指令只是常用操作的入口。

| `/Transport system version` | **版本自查**：模组版本 + 协议号、游戏/Loader/Fabric API 版本、本服数据量、在线人数（所有人可用） |
| `/Transport system debug` | 运行状态（GM）：MSPT、预加载、船/自动驾驶、端口、航点网络、矿车倍率 |

---

## 2. 查询（所有人）

| 指令 | 作用 | 输出 |
|---|---|---|
| `/Transport` `/Transport list` | 列出所有港口 | `· id "名称" 方位 距离`；跨维度显示维度名 |
| `/Transport info <id>` | 单港详情 | 维度 / `X..Y..Z` 范围与尺寸 / 锚点中心 / 码头坐标 / 出港朝向 / 离港冷却 / 距你距离与方位 |

---

## 3. 航行（所有人）

| 指令 | 作用 | 前提 |
|---|---|---|
| `/Transport nav <id>` | 设定航线；**坐在水里的船上时会立刻接管自动航行**（并清除到港冷却） | 目标港必须在当前维度 |
| | | 距离超过 `maxDirectLegBlocks`（默认 400）时**自动插入中转港**，可多段 |
| `/Transport stop` | 取消航线 + 结束自动航行 | 玩家身份 |
| `/Transport autopilot` `on` / `off` | 接管 / 交还舵盘 | 在船上、船在水里、已设航线（**客户端无需安装模组**） |

到达目标港时服务端会判定并自动 `stopNav`，聊天出现 `🤖 自动航行抵达 …`。

若水路被陆地彻底封死，3 次寻路失败后会主动放弃并提示 `⚠ 找不到水路航线…`（不会一直顶着岸磨）。

---

## 4. 港口维护（GM）

| 指令 | 作用 | 示例 |
|---|---|---|
| `/Transport port create <id> <x1> <y1> <z1> <x2> <y2> <z2> <名称…>` | **固定坐标建港**：两个对角点，顺序随意（每轴 min/max 归一化） | `/Transport port create north 96 66 90 136 80 130 北岸码头` |
| `/Transport port createhere <id> <名称…>` | 快捷建港：锚点取命令源位置，尺寸取 `defaultPortSizeX/Z` | `/Transport port createhere south 南岸渔港` |
| `/Transport port setpos <id> <x1> <y1> <z1> <x2> <y2> <z2>` | 用固定坐标改范围 | `/Transport port setpos north 100 64 100 140 82 130` |
| `/Transport port rename <id> <名称…>` | 改名（中文/空格随意） | `/Transport port rename north 北岸 老码头` |
| `/Transport port delete <id>` | 删港 | 同时清掉指向它的航线与自动航行 |
| `/Transport port area <id> [秒]` | **标出港口范围** | 橙色粒子画矩形轮廓（贴地表）+ 四角红色纵向粒子柱显示 Y 范围，默认 15 秒 |
| `/Transport port stop <id> <x y z>` | **手动指定停泊点** | 自动驾驶会精确停在该点；不设则自动取港口水域重心 |
| `/Transport port stop <id> clear` | 取消手动停泊点 | 恢复自动计算 |

**坐标可以按 TAB 补全**：在任意 `x` / `y` / `z` 参数上按 TAB，会填入**你自己当前坐标**（精确到 0.02），不用手打数字。

> 0.3.1 起，快捷建港改名为 `createhere`。原来的 `create <id> <名称>` 与 `create <id> <x1…>` 在解析上**歧义**（贪婪名称也能吃掉 `1`），导致 Brigadier 的补全落到没有补全器的名称分支上，只有第一个坐标能补全。

坐标语义：`(x1,y1,z1)` 与 `(x2,y2,z2)` 是盒子的两个对角。**Y 只作描述，不参与进港/离港/互航判定**（只看 X/Z）。

---

## 5. 其他（GM）

| 指令 | 作用 | 说明 |
|---|---|---|
| `/Transport route start <id> <起> <终>` | 开始录制航线（需在港口内、船上） | GM |
| `/Transport route stop` | 在终点港内结束并保存（**双向可用**） | GM |
| `/Transport route list` `info <id>` `delete <id>` | 查看 / 详情 / 删除 | |
| `/Transport route link <港口> <航线id>` | 让该港口接入航线（双向） | GM |
| `/Transport minecart` | 查看当前矿车速度倍率 | 只读 |
| `/Transport minecart <倍率>` | 设置矿车速度上限倍率（0.25~8.0，1.0 = 原版） | 立即生效并写入 `config/transport.json` |
| `/Transport reload` | 重载 `config/transport.json` | 改配置后不必重启 |
| `/Transport debug` | 运行状态 | 平滑 MSPT / 预加载进行中与本窗口用量 / 熔断状态 / 累计请求 / 熔断次数 / 追踪船只 / 自动航行数 / 港口数量 / 矿车倍率 |
| `/Transport chunktest` | 预加载自检 | 以命令源偏移 (320,0,320) 请求 3×3 区块，报告发出票据数与已加载数 |
| `/Transport chunkcheck` | 自检复核 | 报告上次 `chunktest` 的 9 个区块现在是否已加载 |

### 5.1 铁路线（GM，`/Transport drawing railline …`）

扫描出的铁路线存进 `transport:rail_lines`（`world/data/transport/rail_lines.dat`），并自动下发到所有客户端的地图。

| 指令 | 作用 | 说明 |
|---|---|---|
| `/Transport drawing railline create [名称] [半径]` | **一键建线**：只把脚下这一段连通轨道建成线路 | 不用先 `scan` 出一堆无关线；建完直接给 id/点数/下一步提示；同一段再执行=更新（保留名字/方向/颜色/站点）；默认半径 64；控制台可用 `execute positioned … run` |
| `/Transport drawing railline scan [半径]` | 从命令源位置扫描并生成线路 | 默认 256 格；只扫**已加载区块**（回显里带"已加载区块 N"）；排除废弃矿井；跳过与已锁存线路重叠的部分；会把半径内**所有**连通轨道都建成线路 |
| `/Transport drawing railline list` | 列出线路（id / 名称 / 点数 / 方向 / 是否锁存） | `>` 正向、`<` 反向 |
| `/Transport drawing railline update <id> [半径]` | 重扫并更新这条线路 | **锁存线路也能更新**：保留 id/名称/方向/锁存，只换折线 |
| `/Transport drawing railline dir <id>` | 方向反转（一次一步） | 地图箭头翻转；**自动驾驶岔路口按这个方向走** |
| `/Transport drawing railline color <id> <RRGGBB\|reset>` | 自定义线路颜色 | 6 位十六进制（可带 `#`）；`reset` 恢复默认（未锁存钢灰 / 锁存琥珀） |
| `/Transport drawing railline merge <主线> <续线>` | **把两段线拼成一条** | 解决"单次扫描半径 512 截断长线路"：按端点最近的方向拼接，保留主线的 id/名字/颜色/方向并合并站点，续线删除；端点需在 16 格内，合并后不能超 4000 点 |
| `/Transport drawing railline alias <id> <别名…>` | 给复线起共用名字 | 之后可用别名执行 `dir/color/station/here/goto`；`alias <id> reset` 清除 |
| `/Transport drawing railline bindnear [线路] [半径]` | **和附近最近的另一条线绑定** | 不用记两个 id；不给线路时用你脚下最近的线；默认半径 32（4–128 可调） |
| `/Transport drawing railline bind <id> <other>` | 把两条线绑成一条 | 复线上下行绑一起：**共享名字**（id 各自保留）、自动摆成**方向相反**、缩小到 `railMergeZoom`（默认 1.0 px/格）以下只画一条（名字带 `⇄`）、**颜色/站点/别名共用**、**导航自动换到反方向那条线**；`unbind` 会拆开共享名字；跨维度/已绑定会被拒绝 |
| 地图上悬停线路 **B** | 两段式绑定：第一次按记下这条线，移到另一条线上再按 **B** 完成绑定（**Esc** 取消） | 需要客户端模组 |
| 地图上悬停线路 **U** | 解绑当前悬停的线路 | 需要客户端模组 |
| `/Transport drawing railline unbind <id>` | 解除绑定 | 任一端执行均可 |
| `/Transport system guide` | 快速上手（聊天文本，原版客户端可看） | 完整版见 `docs/GUIDE.md` |
| `/Transport method rail here [线路]` | **免 GM 的铁路导航**（所有玩家） | 和 `drawing railline here` 同一实现；普通玩家/原版客户端用它查距离、方位、下一站 |
| `/Transport drawing railline here [线路]` | 纯文字导航（`drawing railline` 整树需 GM） | 输出最近线路、距离与方位、沿线进度、上一站/下一站；不带参数时只找 64 格内的线 |
| `/Transport drawing railline station add <id> <名称…>` | 把**你站的位置**设为线路站点 | 自动吸附到 12 格内最近的轨道点；同名站点会覆盖 |
| `/Transport drawing railline station remove <id> <名称…>` | 删除站点 | |
| `/Transport drawing railline station list <id>` | 列出站点（名称 + 坐标） | |
| `/Transport drawing railline station goto <id> <站点>` | **设定目的站（跨站不停车）** | 需坐在矿车上；只能选**运行方向前方**的站点（反方向会提示先 R/dir 调转，终点站也不能反向；环线可绕行），沿途站点与未通电动力轨都直接通过 |
| `/Transport drawing railline station resume` | 到站后继续发车 | 玩家下车会自动解除停靠 |
| `/Transport drawing railline station cancel` | 取消目的站 | 之后继续沿线路方向行驶、不停站 |
| `/Transport drawing railline rename <id> <名称…>` | 改名 | 名称写进存档，重启保持 |
| `/Transport drawing railline lock <id>` / `unlock <id>` | 锁存 / 解除锁存 | 锁存后重新扫描不会覆盖 |
| `/Transport drawing railline delete <id>` | 删除（仅未锁存） | 锁存线路会拒绝删除 |
| （通用）线路/站点参数 | `<id>` 也可写成**名称或唯一前缀** | **最后一个参数**（`dir`/`delete`/`unbind`/`lock`/`unlock`/`station list`/`station goto` 的站点/`bind`/`merge`/`here`/`alias` 的别名）可以直接写中文，**不用引号**；不是最后一个参数时（`station add/remove`、`rename`、`color`、`update`、`bind` 的第一个）中文名要加引号，或直接用 id。Tab 补全会自动带引号 |
| `/Transport drawing sketch marker <line> <x> <z>` | 在画线上加/删小方块标记 | 6 格内已有标记则删除，否则在该点新增 |
| `/Transport system refresh` | 让服务端重发全部地图图层 | 地图里按 F5 等价 |

地图上的操作（需 Xaero 世界地图 + 本模组客户端）：悬停铁路线出现信息卡，此时 **R** 反向、**F** 改名、**L** 锁存/解锁、**Delete** 删除（锁存线路不响应删除）。所有按键都只是转发上面这些指令，权限仍由服务端判定。

**地图叠加层的亮/暗规则（与 V 键线路图共用同一套判定）**：站在铁轨上或坐在矿车上时，离玩家 16 格内最近的线路为**可前往线路（亮色）**，其余线路变暗为灰色；**没站在铁轨上且没坐矿车时是常态：所有线路按各自原色显示，不区分可前往**。站铁轨/坐矿车时可前往线路上的站点圆点与名字保持原色，其余站点（以及不可前往线路上的站点）圆点与名字都会变暗；常态下所有站点保持原色可点。前进方向按**矿车速度**判断，矿车停着或站在铁轨上时按**玩家朝向**判断；只算运行方向前方的站点（环线全部可去）；**不再用绑定伙伴线放行逆向站点**。换乘站的每个圆点保持**所在线路的颜色**（0.23.61 起 M 键不再画多色换乘扇区）；M 键地图**不显示所在站功能**（无金环/后缀，0.23.61 起）。点击地图上的站点名字只在站点**可前往**时生效，发送 `/Transport method rail go <站名>`；不可前往的站点不响应点击；站点圆点本身不可点击。

---

## 6. 非指令入口

| 入口 | 行为 |
|---|---|
| 站在港口范围内右键**告示牌** | 打开港口面板：名称、其他港口方位距离、`[导航]` / `[自动航行]` / `[取消]` 可点按钮 |
| **走进/驶入港口范围** | 聊天提示 `⚓ 你进入了 <港口名>（id）`；离开提示 `⛵ 你离开了 <港口名>`（可用 `portEnterNotice` 关闭） |
| **走进/离开闭合区划范围** | 聊天提示 `你进入了区划 <区划名>` / `你离开了区划 <区划名>`（仅「区划」图层的闭合画线；可用 `zoneEnterNotice` 关闭） |
| 地图「画图模式」左键点击 | 落一个画线顶点（12 格内自动吸附港口）；右键收线 |
| 画线**回到起点**再点一下 | 闭合画线 → **区划图层**的闭合区划自动在圈内填成同色半透明面（HUD 会提示「点击闭合成面」），其它图层只描边；无单独开关 |
| 画图模式下 **Ctrl+左键** 点在线路上 | 在线上加一个点标记；点在已有标记上则删除（标记是全服共享的存档数据） |
| 画图模式下 **Shift+左键** 拖动线路端点 | 移动最近的顶点；闭合圈首尾连在一起时，拖动其中一端另一端一起移动 |
| 地图上的画线点 | 顶点小点与 Ctrl 标记**只在画图功能开启时显示**；关闭画图后地图只保留画线本身 |
| 地图上**点击站点名字** | 仅当该站点**亮色（可前往）**时生效：发送 `/Transport method rail go <站名>`（与 V 键线路图一致，非 GM 玩家也可用；需乘车由服务端判定方向/环线）；暗站与站点圆点不响应点击 |
| 按 **V** 打开**线路图** | 地铁线路图形状的线路图界面（仅当前维度）：线路沿线弯折显示；站在铁轨上或坐在矿车上时**可前往的线路与站点亮色显示，其余线路和站点变暗**；**没站在铁轨上且没坐矿车时全部按原色显示、不区分可前往**；普通站为藏青粗环空心底，换乘站为交叠圆环+线路色方块（与墙画/M 键同步）；所在站为金环，且站名用**高亮字体**显示（不再加「· 所在站」后缀，0.23.61 起）；滚轮缩放、左键拖动平移、点击可前往的站名即发 `/Transport method rail go <站名>`；底部按钮「重置视图」/「导航」/「取得地图画」/「完成」（**已删除尺寸按钮**）；导航模式点击目标站规划路线并高亮步骤；点「取得地图画」后进入墙面选择（左键点墙面两个对角，再用取景模式选显示范围） |
| 地图**右键**（画线中） | 立即收线（按下或松开任一事件都会收，避免某些版本事件被地图吃掉） |
| 鼠标在**闭合面内部** | 整块面都算悬停：出现信息卡（带「区域」标记），高亮仍只描那条边线；面中心常驻显示名称 |
| 地图里按 **F1** | 交给地图自己处理（Xaero `GuiMap.hiddenUI`）：连同本模组按钮/图标一起隐藏全部界面，本模组不再拦截 F1 |
| 在地图上悬停铁路线后按 R / F / L / Delete | 反向 / 改名 / 锁存解锁 / 删除（走 `drawing railline` 指令） |

### 6.1 客户端图层与设置（`config/transport-client.json`）

设置界面分两页：

| 页 | 分区 | 开关 |
|---|---|---|
| 第 1 页 · 图层 | **原始图层** | 航线图层（`layerRoutes`：录制航线 + 航点连线）、铁轨图层（`layerRails`：服务端扫描的真实铁轨） |
| 第 1 页 · 图层 | **画线图层** | 海港（`layerSea`）、空港（`layerAir`）、人行（`layerFootpath`）、铁路（`layerRailway`：手绘铁路线）、告示（`layerSigns`）、区划（`layerFree`：新 `SketchKind.FREE`，闭合区划有进出提示） |
| 第 2 页 · 其他 | 地图控件 | 航路图覆盖（`routeMap`）、**画图模式总开关**（`drawTools`）、面板展开（`panelOpen`） |
| 第 2 页 · 其他 | 显示 | 显示航点名称 |

- 画线行为（自动吸附 / 新画线用虚线）**只在地图上**：画图模式下多出一排两个按钮，tooltip 直接写「名称：开/关」；闭合填充只对区划图层生效；画线类型固定一个图标（人行 = 皮靴），不再支持更换图标。
- **画图模式总开关**（`drawTools`，**默认关**）：关着时地图右上角只剩 ⚙（设置）与航路图按钮；打开后画笔、类型、色板、告示牌钉子出现，画笔才能启用。
  进入画图模式后再多出：两个画线开关按钮、**「图层：海港/空港/人行/铁路/区划」**文字，以及只在画图模式出现的图层切换按钮（点击循环）。
- 图层是**客户端**偏好，不进服务器存档；旧配置里的 `layerRaw` 会自动迁移成 `layerRoutes`。
- 铁路线箭头的显示阈值也是客户端配置：`railArrowMinZoom`（默认 `2.0` px/格，缩放小于它不画箭头；想只在最大放大时显示可调到 10 以上）。
- 每条画线有自己的**维度**（创建时的世界），地图只画当前维度的线；`/Transport drawing sketch list` 会显示维度与类型。

> 模组不添加任何自定义方块；港口由坐标定义，告示牌就是"点这里"的物理入口。

---

## 7. 配置对照（`config/transport.json`，`/Transport reload` 生效）

| 键 | 默认 | 影响 |
|---|---|---|
| `defaultPortSizeX` / `defaultPortSizeZ` | 24 / 24 | 仅 `port create <id> <名称>` 快捷写法 |
| `navRefreshTicks` | 20 | 航线下发频率（tick） |
| `autopilotEnabled` | true | 自动航行总开关 |
| `autopilotAutoEngage` | true | 进港坐船是否自动接管 |
| `autopilotSpeed` | 0.64 | 每 tick 前进格数（约 12.8 格/秒） |
| `autopilotTurnRateDeg` | 20 | 每 tick 最大转角 |
| `autopilotLookAheadBlocks` | 6 | 避障前瞻距离 |
| `canalFollowing` | true | 沿运河中轴行驶 |
| `canalMaxHalfWidth` | 5.0 | 半宽小于此值视为运河 |
| `canalLookahead` | 5.0 | 中轴前视距离 |
| `autopilotShoreMarginBlocks` | 4 | 开阔水域期望离岸余量；窄水道自动降级到实际可用值（<1 才放弃） |
| `autopilotMaxBoats` | 16 | 同时自动航行的船上限 |
| `minecartSpeedMultiplier` | 1.0 | 矿车速度上限倍率 |
| `speedThreshold` | 1.2 | 触发预加载的船速（格/tick） |
| `predictSeconds` / `maxPredictBlocks` | 3.0 / 192 | 预加载预测时长与距离上限 |
| `corridorWidth` / `sampleStepBlocks` | 2 / 12 | 预测走廊宽度 / 采样间距 |
| `tickInterval` | 10 | 预加载规划频率 |
| `perPlayerBudgetPerWindow` / `globalBudgetPerWindow` | 24 / 64 | 每玩家 / 全服每窗口新区块配额 |
| `msptPauseThreshold` / `msptResumeThreshold` | 40 / 32 | 熔断与恢复阈值（ms） |
| `ticketTimeoutTicks` | 400 | 预加载票据存活时间 |
| `particleId` / `particlesPerTick` | `minecraft:soul_fire_flame` / 1 | 引导粒子 |
| `guideSpacingBlocks` / `guideSpread` / `guideMinSpeed` | 6.0 / 0.8 / 0.35 | 粒子位置 / 抖动 / 触发速度 |
| `clientSideParticles` | true | 有客户端模组时用客户端粒子；否则服务端兜底 |
| `debugLog` | false | 每 2 秒打印船速/朝向调试日志 |

---

## 8. 可直接抄的组合

```mcfunction
# 建两个港（固定坐标）
/Transport port create north 96 66 90 136 80 130 北岸码头
/Transport port create south 96 66 300 136 80 340 南岸渔港

# 玩家侧：设航线 → 上船（自动接管）
/Transport nav south

# 取消
/Transport stop

# 矿车
/Transport minecart 2.5

# 服务器自检
/Transport debug
/Transport chunktest
/Transport chunkcheck
```

---

## 9. 权限速查（简版）

| 等级 | 能做什么 |
|---|---|
| 0 所有人 | 查询、航行、自动航行、右键告示牌 |
| 2 GM | 港口增删改查 + 矿车倍率 |
| 3 管理员 | 以上全部 + 重载配置 / 诊断 / 预加载自检 |
| 控制台 | 全部 |

## 10. 变更记录（相对旧版 `/port`）

| 旧 | 新 |
|---|---|
| `/port …` 全部 | `/Transport …` |
| `/port remove <id>` | `/Transport port delete <id>` |
| `/port link` / `unlink` | **已移除**（面板本来就列出所有港口，链接只是装饰性的计数） |
| `/port size <id> <x> <z>` | **已移除**（用 `port setpos` 精确给范围） |
| `/port create <id> <x> <z> <名称>` | 改为 `port create <id> <x1 y1 z1 x2 y2 z2> <名称>` |
| 无 | `/Transport help` |
