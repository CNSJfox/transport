# 验收清单

## 1.0.0 发布验收

- [x] `gradlew build` 成功；`gradle.properties` 版本 **1.0.0**（协议保持 13）
- [x] 产物：`transport-1.0.0.jar`（680003 B，SHA256 `30C9959D8ADD7AD360D02F2A25758A804BBEE4BD1D77685E27E4E6EE074DEF08`）、`transport-server-1.0.0.jar`（512451 B，SHA256 `63B8F1428CEAA392FF7323972F6545170DBD538B3485D65A3B48503608B27BE6`）；已复制到 `run\mods`
- [x] `runServer` 启动日志：`localisation loaded (6 locales, 604 keys)`、`ready (version=1.0.0, protocol=13, preload=true, clientParticles=true)`、`command tree check ok (30652 bytes, 1187 argument nodes, all vanilla)`
- [x] RCON `Transport system version` 返回 `mod transport 1.0.0 · protocol 13 (client and server must match)`；服务器已正常停止（exit code 0）（站点缩小/换乘站固定图标改动后重新构建、安装并再次通过）
- [x] 公开仓库整理：README/CHANGELOG/开发文档分离，LICENSE 统一为 MIT，`.github/workflows/release.yml` 支持 `v*` 标签自动发布
- [x] `gradlew compileJava compileClientJava` 与 `gradlew build` 成功（站点圆环样式与 10×X 贴墙修复随 1.0.0 一并发布）
- [x] `RailMapArt` 普通站改为藏青粗圆环（`STATION_OUTLINE=0xFF061D42`）+ 空心底色（`0xFFF2EFE3`）；换乘站保留交叠圆环 + 线路色方块；`MapArtPreview` 重新生成 `docs/demo/mapart_preview_2x2.png`、`_4x4.png`、`_10x10.png`
- [x] `RailMapScreen`（V 键）与 `MapOverlay`（M 键）同步普通站样式：V 键可达普通站改为藏青粗环+纸色心（不再填线色扇区/白心），换乘站改为交叠圆环+线路色方块；M 键低缩放合并图标使用藏青环+纸色空心/换乘交叠环，高缩放保留每线独立站点且圆点为藏青外圈+纸色环+线色圆心；金色所在站环/绿圈导航高亮保留
- [x] V 键站点缩小并固定屏幕像素大小（普通站 `STATION_RADIUS=3`、换乘站 `TRANSFER_RADIUS=4`、不可达站 `UNREACHABLE_RADIUS=2`，不再随缩放倍数变化）；M 键换乘站在所有缩放级别均使用交叠圆环图标（固定 `dot=2`），`squareStations=true` 时交叠圆环改为交叠方块（`fillDot`），普通站仍按 1.5 px/格切换合并/逐线
- [x] 修复 10×X 贴墙：移除 `ItemFrameMapMixin` 中 `columns * rows > 64` 的旧限制，尺寸校验统一为 `1..RailMapArt.MAX_SIDE`（10）；超限时发送 `transport.railline.map_bundle_invalid` 提示并返回成功（不再静默失败导致原版交互）
- [x] `docs/COMMANDS.md`、`docs/GUIDE.md`、`README.md`、`CHANGELOG.md` 已同步；六语言仍为 604 键（无新增语言键）

尚未完成的客户端实机验证：

- [ ] 客户端 V 键线路图/M 键地图实际圆环样式与新换乘图标（`runClient` 启动后自动退出，未完成实机复核）
- [ ] 1.0.0 追加：V 键站点固定小尺寸（普通 3 / 换乘 4 / 不可达 2）在高低缩放下的表现、M 键换乘站始终交叠图标（含设置开启方形皮肤后的交叠方块）、10×7~10×10 墙面地图画上墙（本轮未完成客户端实机复核）

## 0.23.65 改动验收（Minecraft 像素字体 / 帮助占位符本地化 / M 键站点同步）

已由编译与离线渲染验证：

- [x] 新增客户端 `McMapFont`：读取原版 `textures/font/ascii.png` 与 `font/unifont.zip` 点阵，经 `RailMapFont.setProvider` 注入 `RailMapArt`；`TransportClient.onInitializeClient` 初始化时安装；无客户端资源时回退 AWT（服务端指令仍可用）
- [x] 离线 `MapArtPreview` 改用同一套 ascii + unifont 字形（日志 `preview font: bitmap=95 unifont=101849`），重新生成 `docs/demo/mapart_preview_2x2.png`、`_4x4.png`、`_10x10.png`；2×2 站名（最小 14px）与图例（最小 12px）可读
- [x] `/Transport help` 12 种中文参数占位符改为 `transport.help3.arg_*` 六语言键（station/port/airport/route/line/name/from/to/seconds/speed/radius/multiplier），六语言均为 **604** 键且键集完全一致；修复 `arg()` 漏 `transport.` 前缀导致显示原始 key 的问题
- [x] M 键地图站点样式：`RAIL_MERGED_STATION_ZOOM=1.5`；缩放 <1.5 时同名站合并，普通站画白心圆环、换乘站画**交叠圆环 + 线路色方块**图标；缩放 ≥1.5 时每条线路恢复独立站点并重名站按投影对齐 + 横向避让，圆点中心为对应线路颜色
- [x] `gradle.properties` 升到 0.23.65；README/GUIDE 同步；协议保持 13（无网络/存档格式变更）

已由服务端验证（`runServer` + RCON）：

- [x] 启动日志：`localisation loaded (6 locales, 604 keys)`、`ready (version=0.23.65, protocol=13, ...)`、`command tree check ok (30652 bytes, 1187 argument nodes, all vanilla)`
- [x] RCON `Transport system version` 返回 `mod transport 0.23.65 · protocol 13 (client and server must match)`；`Transport help player|build rail|build route|build port|system` 输出中占位符已本地化为 `[station]`/`[line]`/`[value|auto]`/`[radius]`/`[seconds]` 等，无原始 `help3.arg_*` key
- [x] 产物：`transport-0.23.65.jar`（683778 B）、`transport-server-0.23.65.jar`（514606 B）已复制到 `run\mods`，SHA256 前缀 `FD5A59C3F9641101` / `D3700C7E8B56ABC8`（build 与 run 一致）；服务器正常停止（exit code 0）

已由客户端实机验证（`gradlew runClient`）：

- [x] 客户端初始化：6 locales 604 keys、ready (version=0.23.65, protocol=13)；integrated server 命令树 30145 B / 1172 nodes all vanilla
- [x] `McMapFont` 资源加载成功：日志 `MC pixel map font loaded (2413 bitmap + 101849 unifont glyphs)`，不再回退 AWT；V 键选墙生成 1×1 地图画流程正常完成
- [x] `RailMapFont` 客户端注入后，离线 `MapArtPreview` 与游戏内墙图共用同一套 ascii + unifont 字形（2×2 站名最小 14px、图例最小 12px）
- [x] M 键地图在 3.0× 缩放（≥1.5）下按线独立绘制站点，圆心使用线路色；仅能观察单线站点，换乘/合并图标尚未覆盖

尚未覆盖的客户端场景：

- [ ] 多线换乘站在 M 键地图 <1.5 缩放的合并图标与 ≥1.5 缩放的逐线拆开表现（测试世界只有一条带站点的线路）
- [ ] V 键选墙生成 2×2 地图画后的游戏内中文点阵实际观感
- [ ] 客户端中文/英文 `/Transport help` 占位符显示（服务端英文已由 RCON 验证）

## 0.23.64 改动验收（墙图换乘图标 / 2×2 字号）

已由编译与离线渲染验证：

- [x] 换乘站图标改为交叠圆环：`StationPoint` 由 record 改为 class，按每条线在站点附近线段方向累计横/竖计数（`directionAt`），`lobesVertical()` 决定竖排/横排；`drawTransferStation` 画深蓝粗外框圆环（`TRANSFER_OUTLINE=0xFF0E1F3A`）、白底内圈和每线颜色方块，2 条线为双圆、3 条线为三圆；普通站保持统一大小白心圆点
- [x] 站名避让半宽/半高按横排或竖排切换；小图字号下限提高：站名最小 **14px**（原 8px）、图例最小 **12px**（原 8px），大图上仍封顶 20px/16px
- [x] 离线预览 `tools/demo/MapArtPreview.java` 重新生成 `docs/demo/mapart_preview_2x2.png`、`_4x4.png`、`_10x10.png`；`MapArtPreview` 接入新接口后可运行，4×4 预览可见 3 线交汇站（中央车站）竖排三圆、两线换乘（东港/会展中心/科技园）横排双圆
- [x] `gradle.properties` 升到 0.23.64；README/GUIDE/COMMANDS 同步；协议保持 13（无网络/存档格式变更）

已由服务端验证（`runServer` + RCON）：

- [x] 启动日志：`localisation loaded (6 locales, 592 keys)`、`ready (version=0.23.64, protocol=13, ...)`、`command tree check ok (30652 bytes, 1187 argument nodes, all vanilla)`
- [x] RCON `Transport system version` 返回 `mod transport 0.23.64 · protocol 13 (client and server must match)`，服务器正常停止（exit code 0）
- [x] 产物：`transport-0.23.64.jar`（672941 B）、`transport-server-0.23.64.jar`（513085 B）已复制到 `run\mods`，SHA256 前缀分别 `20B417372FF75158` / `8CB5F67802195438`
- [x] 改动字体下限后重新构建出的包再次启动验证通过（协议 13、六语言各 592 键、命令树 all vanilla、RCON 0.23.64）

仍待客户端实机复核：

- [ ] 2×2 地图画在墙面展示框上的实际中文可读性与换乘图标自适应方向
- [ ] 服务端/客户端 `Transport system version` 与 jar 安装复核

## 0.23.63 改动验收（墙图样式修正 / 10×10 上限）

已由编译与离线渲染验证：

- [x] `RailMapArt` 站点统一大小（`stationRadius=clamp(2..6, round(1.6*unit))`），换乘站不再额外放大、不再绘制多色扇区，白心圆 + 深色外圈
- [x] 浅色白底地铁线路图风格：`BACKGROUND=0xFFF2EFE3`、`INK=0xFF1F2329`、`LEGEND_BG=0xFFEDE7D5`；线路/站名/图例字号均设上下限（线宽 2~6px、站点半径 2~6px、站名 8~20px、图例 8~16px）
- [x] 图例按 `名称.trim().toLowerCase()+"#"+颜色` 去重，同名同色的绑定复线只列一次；仍只列取景范围内的线路
- [x] `RailLineData.addStation` 移除跨所有线路的同名 8 格坐标复用，只吸附本线最近折线点；绑定复线仍由 `syncStationPartner` 按各自轨道同步
- [x] 地图画上限 `RailMapArt.MAX_SIDE=10`、`WallMapSelection.MAX_SIDE=10`，服务端 `WallMapService` 使用 `RailMapArt.MAX_SIDE` 校验，即 V 键选墙与命令 `[列x行]` 最多 10×10
- [x] 离线预览 `tools/demo/MapArtPreview.java` 生成 `docs/demo/mapart_preview_2x2.png`（256×256）、`mapart_preview_4x4.png`（512×512）、`mapart_preview_10x10.png`（1280×1280，100 格）：示意网络 6 条线（含一对同名同色绑定复线）图例只显示 5 条、所有站点同大小、中文站名正常
- [x] `gradle.properties` 升到 0.23.63；README / TESTING / COMMANDS / GUIDE 同步更新；协议保持 13（无网络格式变更）

已由服务端验证（`runServer` + RCON）：

- [x] 启动日志：`localisation loaded (6 locales, 592 keys)`、`ready (version=0.23.63, protocol=13, ...)`、`command tree check ok (30652 bytes, 1187 argument nodes, all vanilla)`
- [x] RCON `Transport system version` 返回 `mod transport 0.23.63 · protocol 13 (client and server must match)`，服务器正常停止
- [x] 产物：`transport-0.23.63.jar`（671622 B）、`transport-server-0.23.63.jar`（511794 B）已复制到 `run\mods`，SHA256 前缀分别 `03FEE7E7DE0C5932` / `FD3917D506AC2C34`

仍待客户端实机复核：

- [ ] 墙上实际放置 10×10 地图画与更小字号在墙上观看效果
- [ ] 双线交叉处设置不同名站点时坐标不再互相吸附、同线站点仍正常吸附（可见于 V 键和地图画）
- [ ] 新版本 jar 放回 `run\mods` 后客户端复核 0.23.63

## 0.23.62 改动验收（分层帮助 / 墙画整组取下 / 图例裁剪 / 方形站点）

已由编译与代码检查验证：

- [x] 六语言各 **592** 键且完全一致（新增 `transport.help3.*` 74 键 + `transport.settings.toggle.squareStations` 1 键；旧 `help2.*` 保留兼容但界面改用 `help3.*`）
- [x] `TransportCommand.help` 改写为分层树：`/Transport help` 根页三分类；`help player` 一页；`help build` 总览 + `build port/route/airport/rail/drawing` 子页；`help system` 一页；所有参数为原版 literal，无自定义 ArgumentType
- [x] `RailMapArt`：`buildLegend` 只输出「颜色块 + 线路名」，并先用线段-矩形相交/站点/折点判断过滤掉不在取景范围内的线路；`unit` 传入取景换算
- [x] `WallMapService`：每格地图与单张地图不再设置 `CUSTOM_NAME`/`ITEM_NAME`，仅包裹保留名称；地图自定义数据新增 `tw_group`（同一次生成的整组共享），`tw_x/tw_y/tw_w/tw_h` 保留
- [x] `ItemFrameMapMixin` 新增 `dropItem(ServerLevel, Entity, boolean)` HEAD 注入：清除同 `tw_group` 的全部展示框地图（`setItem(EMPTY,true)` + `setInvisible(false)`），若原版会掉落展示框则照常掉落（破坏时）；`interact` 贴图前先完整校验全部格子，避免半贴
- [x] 新增 `ClientConfig.squareStations` + 设置第 2 页显示分区开关；`RailMapScreen` 的 `markerFill/markerSectors/markerRing` 与 `MapOverlay` 的 `fillDot` 在开关开启时用方形绘制（V 键多色扇区同样方形化），关闭时保持圆形
- [x] `gradle.properties` 升到 0.23.62；README / TESTING / COMMANDS / GUIDE 更新；协议保持 13（无网络格式变更）

已由客户端实机验证（含 0.23.62 更新 `run\mods` 后复核；截图在 `docs/demo/client_verify_wall_2x1.png`、`client_verify_wall_cleared.png`、`client_verify_square_setting.png`、`client_verify_square_v.png`、`client_verify_square_m.png`）：

- [x] `/Transport help` 根页与 `/Transport help build rail` 子页排版正常（分类/权限提示完整）
- [x] V 键底栏只有 4 个按钮（重置视图 / 导航 / 取得地图画 / 完成），无尺寸按钮
- [x] 「取得地图画」→ 左键依次点墙上两点（同面墙校验、Esc/超 8 格提示）→ 取景界面拖动缩放 → 生成：1×1 直接给单张地图，2×1 给包裹；聊天提示包含格数与张数
- [x] 2×1 包裹对左上角展示框使用：两张地图一次铺满、展示框变隐形、墙面显示深色地铁图与中文线路名（图例「rail_7c0 / 万米主线 / 环线 / 坡道 / 分叉主线 / 复线甲 / 复线乙」）
- [x] 空手左键点其中一块地图：两块地图同时消失、两个展示框恢复可见（整组取下生效）

已复核（更新 `run\mods` 后的 0.23.62 客户端）：

- [x] 设置界面第 2/2 页「显示」分区出现「方形站点皮肤：开/关」；切换为「开」后完成，M 键地图与 V 键线路图的站点圆点均变为**正方形**（V 键当前站方形金环、白色方心），关闭后恢复圆形
- [x] 破坏/左键取下展示框时同组地图一并清除、其余展示框恢复可见（见上文 2×1 实测）

仍待复核：

- [ ] 墙画图例只显示取景框内的线路（缩放/平移取景后重新生成，或对比 `RailMapArt` 的线段-矩形相交过滤）
- [ ] 每格地图物品名不再带「第几列 第几行」（代码检查已通过，未拉取物品提示截图对比）
- [ ] 3×2 等多格组合一次贴满与整组清除（本轮只实测 2×1）

已由专用服/RCON 验证（0.23.62）：

- [x] 构建安装 0.23.62 后日志 `[transport] localisation loaded (6 locales, 592 keys)`、`[transport] ready (version=0.23.62, protocol=13, preload=true, clientParticles=true)`、`[transport] command tree check ok (30652 bytes, 1187 argument nodes, all vanilla)`，无 ERROR / Exception
- [x] 服务端运行中 `Transport system version` → `mod transport 0.23.62 · protocol 13 (client and server must match)`，数据 `7 rail lines · 0 drawn lines · 1 harbours`
- [x] 分层帮助在服务端命令树中可解析：`Transport help build port` 输出港口子页（含 `Transport help build route` 跳转提示）
- [x] RCON `stop` 后服务器正常保存退出（BUILD SUCCESSFUL，exit code 0）
- [x] 构建产物：`transport-0.23.62.jar` 671628 字节、`transport-server-0.23.62.jar` 511799 字节；`run\mods` 中只有 0.23.62 这两个 Transport jar，SHA-256 前缀与 `build\libs` 一致（客户端 4289EB37EA425209 / 服务端 E5F857724A728B33）

## 0.23.61 改动验收（跨线导航 / 区划文案 / 所在站高亮 / 墙面地图画）

已由编译与代码检查验证：

- [x] 6 个语言文件各 517 键且键集合完全一致（新增 `transport.railmap.crop_*`、`wall_*`、`map_upload_*` 与 `transport.railline.map_bundle_name`/`map_wall_given`/`map_bundle_invalid`/`map_frames_missing`，删除 `transport.railmap.size_button`；`msg.entered_zone/left_zone` 改为不含「区划」的措辞）
- [x] `RailNavPlanner`：换乘时结束上一段并 `legLine=null`，下一段 MoveEdge 重新记录 `legFromNorm`，修复跨线导航面板显示 `null → 站` 和只高亮一段的问题
- [x] `RailMapScreen`：删除底栏尺寸按钮；所在站不再加后缀，改为高亮颜色 `0xFFB45309`；M 键 `MapOverlay` 移除所在站金环/后缀；M 键换乘站统一按所在线路颜色画圆点（移除多色扇区与白心换乘点）
- [x] `WallMapSelection`：V 键点「取得地图画」回到世界进入选墙模式；左键第一点/同面墙对角第二点，校验同朝向同平面、每边 ≤8，Esc/打开界面取消；`AttackBlockCallback` 仅客户端拦截并阻止破坏
- [x] `RailMapScreen` 取景模式：框外压暗 + 白边，拖动/缩放选择显示范围，确认后 `RailMapArt` 按取景框折算 layout 坐标并生成 `wall.columns()×wall.rows()` 张 128×128 调色板格子，经 `WallMapTilePayload` 上传
- [x] `WallMapService`：协议 13 校验（已握手 + 1..8 格 + 16384 字节），逐格先生成锁定地图并写 `tw_x/tw_y/tw_w/tw_h` 自定义数据；单张直接给地图，多张用 `Items.BUNDLE`（`BundleContents`）并写 `tw_quick/tw_w/tw_h`；缺画/建图失败的提示键齐全
- [x] `ItemFrameMapMixin`：对带 `tw_quick` 的包裹使用展示框时，按 Image2Map 的朝向/向右/向下/旋转规则查找整面墙上的空展示框，全部存在才放置并隐藏展示框、消耗包裹；缺框/占用/数量不符时不消耗并提示
- [x] 服务端与客户端均已注册新 payload/服务/选墙回调；`gradle.properties` 升到 0.23.61；README / GUIDE / COMMANDS / TESTING 已更新

已由专用服/RCON 验证：

- [x] 构建安装 0.23.61 后日志 `[transport] localisation loaded (6 locales, 517 keys)`、`[transport] ready (version=0.23.61, protocol=13, preload=true, clientParticles=true)`、`[transport] command tree check ok (30568 bytes, 1187 argument nodes, all vanilla)`，无 ERROR / Exception
- [x] `Transport system version` → `mod transport 0.23.61 · protocol 13 (client and server must match)`，数据 `7 rail lines · 0 drawn lines · 1 harbours`
- [x] 默认 `runServer` 正常启动，RCON `stop` 后正常保存并退出（BUILD SUCCESSFUL，exit code 0）
- [x] 构建产物：`transport-0.23.61.jar` 658254 字节、`transport-server-0.23.61.jar` 499077 字节；`run\mods` 中只有 0.23.61 这两个 Transport jar，哈希与 `build\libs` 一致

待客户端实机确认：

- [ ] 跨线导航：多线换乘时面板每段显示正确起点/终点，所有段都高亮
- [ ] 区划进出聊天提示文案为「你已进入 XX / 你已离开 XX」
- [ ] V 键所在站只有金环与高亮站名，无 `· 所在站` 后缀；M 键无所在站金环/后缀；M 键站点颜色按所在线显示
- [ ] V 键底栏只有 4 个按钮（重置视图/导航/取得地图画/完成），无尺寸按钮
- [ ] 点「取得地图画」→ 左键两点选墙（不同面/超 8 格/Esc 提示）→ 取景框拖动缩放 → 生成后收到包裹；在预摆好的展示框墙上对左上角使用，整面墙贴满、中文站名正常显示；缺框/数量不符提示且不消耗
- [ ] 画线模式外仍无 Delete 提示；F1 仍隐藏全部界面（0.23.60 回归）

## 0.23.60 改动验收（V/M 可达方向与所在站 / 换乘多色 / 导航 / F1 / 多格地图画）

已由专用服/RCON 验证：

- [x] 构建并安装：`transport-0.23.60.jar`（客户端，637322 字节，含 F1 齿轮/悬停卡修复）与 `transport-server-0.23.60.jar`（482804 字节）；`run\mods` 中 Transport 只有这两个 jar
- [x] 启动 0.23.60：日志 `[transport] localisation loaded (6 locales, 501 keys)`、`[transport] ready (version=0.23.60, protocol=12, preload=true, clientParticles=true)`、`[transport] command tree check ok (30568 bytes, 1187 argument nodes, all vanilla)`，无 ERROR / Exception
- [x] `Transport system version` → `mod transport 0.23.60 · protocol 12 (client and server must match)`，数据 `7 rail lines · 0 drawn lines · 1 harbours`
- [x] `Transport help` 正常输出新版命令树
- [x] 服务端正常停止（exit code 0）

已由编译与代码检查验证：

- [x] 6 个语言文件各 501 键且键集合完全一致（新增 `transport.railmap.*` 导航/所在站/尺寸键）
- [x] `RailAccess`：按矿车速度判方向，停着或步行/站在铁轨上按玩家朝向；双线优先用脚下铁轨方块判定当前线，其次线路线段；只从当前线取前方站，环线全可达；不再用绑定伙伴线放行逆向站点；`currentStationName()` 提供所在站
- [x] `TransportCommand`：`nearestRailLine`/`destinationBehind`/`railQuickGoList` 与服务端 `railLineStationGoto` 已按同一朝向/方向规则对齐；伙伴线逆向改道已删除；5 秒提示节流仍保留
- [x] `RailMapScreen`：所在站金环+「所在站」后缀；换乘站多色扇区圆点；底栏尺寸按钮循环 1×1~8×8（默认 2×2）并生成多格地图画；「导航」按钮进入/退出导航模式，点目标站调用 `RailNavPlanner` 做最少换乘/最少站数路径并高亮、列出步骤；逆向/不可达站不可点击；关闭按钮与旧行为保留
- [x] `RailNavPlanner`：按站名建图（同线相邻站边、同名换乘边、环线闭合），Dijkstra 权重为换乘次数优先、站数其次
- [x] `RailMapArt`：深色地铁墙图主题，线路颜色/站名/线路名图例/编号徽章/换乘多色圈/换乘虚线连接；多格拼接（≤8×8）
- [x] `MapOverlay`（M 键 Xaero）：同步多色换乘扇区圆点、所在站金环与后缀、方向可达；箭头仍只在线两端；点击站名仍受可达限制
- [x] `MapButton` 不再拦截 F1，`hidden()` 通过反射读取 Xaero `GuiMap.hiddenUI`，F1 隐藏时本模组按钮/面板一起隐藏
- [x] `SketchPen`：未开启画图模式时不再显示左下角 Delete 提示（画线顶点/标记点仍只在画图模式显示）
- [x] README、docs/GUIDE.md、docs/COMMANDS.md 已更新

已由客户端实机（`gradlew runClient`，单人测试世界 `Transport测试场`，Player633）验证：

- [x] V 键线路图正常打开：标题 `当前线路：万米主线 · 所在站：1`，所在站显示金环与「1 · 所在站」标签
- [x] V 键底栏依次显示「重置视图 / 地图画 2×2 / 导航 / 取得地图画 / 完成」；点尺寸按钮 2×2 → 3×2 循环正常
- [x] 点「导航」后按钮变色为「导航中」，提示改为「点击目标站点规划路线（从所在站出发）」；点选 end 后出现 `导航：1 → end（1 站）` / `■ 万米主线：1 → end（1 站）` 面板，并把对应线路段高亮为黄色
- [x] 点「取得地图画」（3×2）后聊天栏提示 `已生成 3×2 地图画（7 条线，共 6 张）…`，快捷栏得到 6 张地图，`run\saves\Transport测试场\data\minecraft\maps\0..5.dat` 生成；离线解码预览可见深色底、7 条线图例、站名与线路图形（`docs/demo/railmap_mapart_3x2.png`）
- [x] M 键打开 Xaero 世界地图：铁路叠加层显示所在站金环；首次按 F1 发现右上角 ⚙ 空壳与悬停线路卡仍显示，修复 `MapButton`/`MapOverlay` 后重新构建并复验：按 F1 后全部界面（Xaero 按钮、本模组按钮、悬停卡、⚙）均隐藏
- [x] 客户端日志：`localisation loaded (6 locales, 501 keys)`、`ready (version=0.23.60, protocol=12, …)`、单人内服务器 `command tree check ok (30061 bytes, 1172 argument nodes, all vanilla)`
- 实机截图：`docs/demo/client_verify_railmap.png`（所在站金环）、`client_verify_railmap_nav.png`（导航规划与高亮）、`client_verify_mapart_given.png`（生成 3×2 共 6 张地图）、`client_verify_map.png`（M 键叠加层）、`client_verify_map_f1.png`（F1 隐藏全部界面）

待客户端实机确认：

- [ ] V/M 键：站在铁轨/矿车中只亮前方站，逆向站变暗且不能点击；双线两个方向都能正确显示（用朝向/车速切换）
- [ ] V/M 键：换乘站显示所有经过线路的颜色（测试世界只有一条线带站点，无法覆盖换乘）
- [ ] V 键：导航含换乘、环线、终点折返时的路径与步骤正确；无起点/同站/无路线提示正确
- [ ] V 键：底栏尺寸按钮 4×4 以上及 8×8 上限的正常生成；地图画贴到展示框墙上的整体观感
- [ ] 画线模式关闭时左下角不再出现 Delete 提示；删除/悬停等画线操作未回归
- [ ] 在双线/终点站实际乘车验证 `目的地站` 设定不再出现只能设一个方向的情况
- [ ] 与 0.23.59 握手的回归：原版客户端仍可进服，旧版本客户端/服务端仍被断开

## 0.23.59 改动验收（版本握手 / 无模组 HUD / 5 秒提示节流 / 客户端 jar 改名）

已由专用服/RCON 验证：

- [x] 构建并安装：`transport-0.23.59.jar`（客户端，601642 字节，已去 `-client` 后缀）与 `transport-server-0.23.59.jar`（474172 字节）；`run\mods` 只剩这两个 Transport jar，哈希与 `build\libs` 一致
- [x] 启动 0.23.59：日志 `[transport] localisation loaded (6 locales, 489 keys)`、`[transport] ready (version=0.23.59, protocol=12, preload=true, clientParticles=true)`、`[transport] command tree check ok (30568 bytes, 1187 argument nodes, all vanilla)`，无 ERROR / Exception
- [x] `Transport system version` → `mod transport 0.23.59 · protocol 12 (client and server must match)`，数据 `7 rail lines · 0 drawn lines · 1 harbours`
- [x] 服务端正常停止（exit code 0）

已由编译与代码检查验证：

- [x] 6 个语言文件各 489 键、键集合完全一致；新增 `transport.net.*` 键
- [x] `TransportNetwork` 双向注册 `VersionPayload`（`transport:version`），`PROTOCOL_VERSION = 12`；`TransportMod` 在发送加入数据前调用 `TransportHandshake.begin`，断线/停机清理已验证状态
- [x] Fabric API 源码确认：玩家通道在 configuration 阶段经 CommonRegisterPayload 交换，进入 play 前 `ClientPlayNetworking.canSend` / `ServerPlayNetworking.canSend` 即可用，JOIN 时握手与地图下发时序成立
- [x] 无模组 HUD：`Localizer.actionBar` 对未握手客户端按玩家语言展开为纯文本，对已握手客户端发送可翻译组件；`RailFollower`（到站/需设目的地/速度栏）、`ServerSteering` ETA、`MinecartSpeedLogMixin` 速度栏均已改用；硬编码中文 `🚉 x 格/秒` 已移除
- [x] 无线路/无铁轨提示按玩家 5 秒节流（`TransportCommand.replyNoLine`），`create_no_rail` 与 `quick_no_line` 共用

待客户端实机确认：

- [ ] 新客户端 + 新服务端正常进服，HUD 正常
- [ ] 旧客户端（0.23.58）+ 新服务端：进服时被断开并显示 `transport.net.client_outdated`（提示更新客户端）
- [ ] 新客户端 + 旧服务端（0.23.58）：进服时被客户端断开并显示 `transport.net.server_outdated`
- [ ] 版本/协议不匹配（未来版本）时双方断开并显示 `transport.net.version_mismatch`
- [ ] 原版客户端（无 Transport）正常进服，动作栏/聊天提示为本地化纯文本而非 `transport.*` 原始键
- [ ] 新客户端 + 原版服务端：进服后聊天栏显示一次 `transport.net.server_absent`
- [ ] 附近无线路/无铁轨提示 5 秒内最多出现一次；Tab 补全不会连续刷聊天栏
- [ ] 客户端 jar 放入 `run\mods`（无 `-client` 后缀）能被加载

## 0.23.58 改动验收（常态恢复原色 / 闭合圈端点连动 / 画线点只在画图时显示）

已由专用服/RCON 验证：

- [x] 启动 0.23.58：`[transport] localisation loaded (6 locales, 485 keys)`、`[transport] ready (version=0.23.58, protocol=11, preload=true, clientParticles=true)`、`[transport] command tree check ok (30568 bytes, 1187 argument nodes, all vanilla)`，日志无 ERROR / Exception
- [x] `Transport system version` → `mod transport 0.23.58 · protocol 11`，数据 `7 rail lines · 0 drawn lines · 1 harbours`
- [x] `Transport method rail map` → `This command must be run by a player.`（命令节点存在）
- [x] 服务端已正常停止（exit code 0）

已由编译与离线检查验证：

- [x] `gradlew.bat build` 编译通过（0.23.58 两 jar 已装入 `run\mods`）
- [x] `RailAccess`：未站铁轨且未坐矿车时 `neutral() == true`；站在铁轨（脚下方块）或在矿车上才进入亮/暗判定；`MapOverlay` 与 `RailMapScreen` 常态下线路与站点保持原色、可点
- [x] `SketchPen`：Shift 拖闭合圈端点时，松开后连续发送两条 `movepoint` 指令把首尾一起移动；`connectedEndpoint` 仅识别点数 ≥3 且首尾 ≤4 格的闭合圈
- [x] `MapOverlay`：顶点小点与 Ctrl 标记只在 `SketchPen.isEnabled()`（画图功能开启）时绘制
- [x] 文档（GUIDE / COMMANDS / TESTING / README）已同步 0.23.58 规则

待客户端实机确认：

- [ ] 没站在铁轨上且没坐矿车时，线路与站点显示各自原色（不是灰色、也不整体变暗）；站上铁轨或坐上矿车后才按可前往规则亮/暗
- [ ] 闭合圈 Shift 拖动一端时另一端同步移动（老数据首尾差几格也生效）
- [ ] 关闭画图功能后地图不显示顶点小点与 Ctrl 标记，开启后恢复显示

## 0.23.57 改动验收（区划图层 / 恢复 16 格最近线路判定）

已由专用服/RCON 验证：

- [x] 启动 0.23.57：`[transport] localisation loaded (6 locales, 485 keys)`、`[transport] ready (version=0.23.57, protocol=11, preload=true, clientParticles=true)`、`[transport] command tree check ok (30568 bytes, 1187 argument nodes, all vanilla)`，日志无 ERROR / Exception
- [x] `Transport system version` → `mod transport 0.23.57 · protocol 11`，数据 `7 rail lines · 0 drawn lines · 1 harbours`
- [x] `Transport method rail` 帮助行仍显示 `map [cols x rows] [line] create a framed wall map (with station names)`
- [x] `Transport method rail map` / `map 2x2` → `This command must be run by a player.`（命令节点存在）
- [x] `Transport sketch icon x a` → `Incorrect argument for command`（选图标指令已删除）
- [x] `Transport method rail info rail_7c0` 正常（140 点 / 未锁存 / 站点 0）
- [x] 6 个语言文件各 485 键、键集合完全一致；`transport.map.opt_fill.*` 已删除，`transport.msg.entered_zone` / `left_zone` 六语齐全

代码与离线验证：

- [x] `gradlew.bat build` 编译通过（0.23.57 两 jar 已装入 `run\mods`，哈希一致）
- [x] `RailAccess`：移除“未站铁轨且未坐矿车则全部变暗”门控，恢复 0.23.56 之前按 16 格内最近线路判定的亮/暗规则
- [x] `ZoneNotifier`：每 5 tick 检查，仅 `SketchKind.FREE` 闭合并面积/首尾达标区划；偶奇射线判定进入/离开，支持重叠区划，`zoneEnterNotice` 默认开；进入/离开走六语 `msg.entered_zone` / `msg.left_zone`
- [x] `MapOverlay`：删除画线悬停卡片图标；`MapButton` 画线开关只剩 吸附/虚线 两个；闭合填充仅对 `SketchKind.FREE` 生效
- [x] 客户端/资源中已无 `sketchFill`、`opt_fill`、`opt_icons`、`showLineIcons`、`IconPickerScreen`、`自由图层` 残留

待客户端实机确认：

- [ ] 没站在铁轨上且没坐在矿车上时，16 格内最近线路及站点保持原色可点（不再整体变暗）；16 格内无线路时仍全部变暗
- [ ] 「区划图层」名称在设置/地图按钮/悬停卡片显示正确
- [ ] 走进/离开闭合区划时收到聊天提示（多区划重叠、跨维度不串提示；`zoneEnterNotice=false` 可关）
- [ ] 画线闭合填充只对区划图层生效，其它画线图层只描边
- [ ] 画线悬停卡片不再显示图标，地图按钮只剩两个画线开关

## 0.23.56 改动验收（地图/线路图细节修正）

已由专用服/RCON 验证：

- [x] 启动 0.23.56：`[transport] localisation loaded (6 locales, 485 keys)`、`[transport] ready (version=0.23.56, protocol=11, preload=true, clientParticles=true)`、`[transport] command tree check ok (30568 bytes, 1187 argument nodes, all vanilla)`，日志无 ERROR / Exception
- [x] `Transport system version` → `mod transport 0.23.56 · protocol 11`
- [x] `Transport method rail` 帮助行显示 `map [cols x rows] [line] make a framed wall map (with station names)`
- [x] `Transport method rail map` / `map 2x2`（RCON 控制台不是玩家）→ `This command must be run by a player.`（命令节点存在，分发到 `railMapArt`）
- [x] `Transport drawing sketch icon x a` → `Incorrect argument`（选图标指令已删除）
- [x] `Transport method rail info rail_7c0` 仍正常（140 点 / 未锁存 / 站点 0）
- [x] 6 个语言文件各 485 键、键集合完全一致（zh_cn/en_us/es_es/fr_fr/pt_br/ru_ru）

代码与离线验证：

- [x] `gradlew.bat build` 编译通过（0.23.56 两 jar 已装入 `run\mods`）
- [x] 离线地图画校验 `tools/demo/MapArtCheck.java` 输出 `docs/demo/railmap_wallcheck_1x1.png` / `_2x2.png` / `_3x2.png`：多格切片与站名标注正常（AWT 站名 + 256 色地图调色板）
- [x] `RailFollower`：`arrive()` 发 `ClientboundStopSoundPacket(MINECART_INSIDE, NEUTRAL)`；平轨逐段判站，软刹距离按同名站全算
- [x] `RailAccess`：未站在铁轨且未坐矿车时返回空（全部变暗）；移除终点站反向选站（终点折返逻辑），环线仍可绕行
- [x] 地图 F1：`MapButton` 通过 `ScreenKeyboardEvents.allowKeyPress` 接管 F1，按钮与图标一起隐藏；`renderAbove`/`afterExtract` 均先同步隐藏状态
- [x] 地图叠加层线路类型补上 `SKETCH_FREE`（`ClientConfig.LineLayer`、`showsSketch`、`MapButton.layerLabel`）
- [x] 画线图标功能清理：删除 `IconPickerScreen`、G 键、`sketch icon` 指令、`showLineIcons` 开关、地图上线旁的图标；每种画线类型固定一个图标（人行 = `LEATHER_BOOTS`）

待客户端实机确认：

- [ ] 地图界面按 F1：右上角按钮与图标一起隐藏/显示，不再残留图标
- [ ] 导航不能逆向：终点站选后方站被拒绝并提示（环线绕行除外）；V 键/地图亮暗与 `go` 判定仍一致
- [x] ~~没站在铁轨上且没坐矿车时，V 键线路图与 Xaero 地图叠加层全部线路站点变暗；站上铁轨或在矿车上才点亮可前往线路~~ → 0.23.57 已撤销：恢复按 16 格内最近线路判定（不要求站铁轨/坐矿车）
- [ ] 到站后矿车行驶声立即停止（不再在到站后继续响）
- [ ] V 键站名标签不再乱压线路/站点，拥挤处减少重叠
- [ ] 终点站能稳定停车（不再偶发冲过终点站不停）
- [ ] 墙上地图画支持多格：`/Transport method rail map 2x2`、`3x2` 等生成多张、按物品名（第几列 第几行）放进相邻展示框拼接，并显示站点名称；单张 1x1 也可显示站名
- [ ] 画线旁边不再显示图标、没有换图标入口；人行固定为皮靴图标；地图图层类型有区划图层（原自由图层）
- [ ] 远程专用服无系统字体时，地图画仍生成（站名可能省略）；有字体时站名正常

## 0.23.55 改动验收（地图叠加层同步 / 4 语种补齐）

已由专用服/RCON 验证：

- [x] 启动 0.23.55：`[transport] localisation loaded (6 locales, 486 keys)`（es/fr/pt/ru 由 109 键补齐到 486 键，与中英一致）
- [x] `[transport] ready (version=0.23.55, protocol=11, preload=true, clientParticles=true)`
- [x] `Transport system version` → `mod transport 0.23.55 · protocol 11`
- [x] `[transport] command tree check ok (30599 bytes, 1189 argument nodes, all vanilla)`，日志无 ERROR / Exception

代码与编译验证：

- [x] 新增 `dev.transport.route.RailAccess`，V 键线路图（`RailMapScreen`）与 Xaero 地图叠加层（`MapOverlay`）共用同一套可达判定（最近 16 格线路、前方站、绑定伙伴线、终点折返、环线）
- [x] `gradlew compileJava compileClientJava` 通过
- [x] 语言文件 6 个 locale 各 486 键、键集合完全一致（`tools/merge_lang_parts.py` 校验通过）

待客户端实机确认：

- [ ] Xaero 地图叠加层：可前往线路亮色，其余线路变暗为灰色；可前往站点圆点与名字原色，不可前往的圆点与名字变暗
- [ ] 未乘车时：玩家 16 格内最近线路的所有站点可达；乘车时只算运行方向前方站点，伙伴线同名站、终点折返、环线规则与 `/Transport method rail go` 及 V 键线路图一致
- [ ] 点击地图上亮色站点名字发送 `/Transport method rail go <站名>` 并能前往；点击暗站与站点圆点无反应
- [ ] 语言设为 es_es / fr_fr / pt_br / ru_ru 时，地图叠加层（图层名、信息卡、快捷键）、设置界面、画线、铁路/港口/机场提示均显示对应语言，不再回退英文

## 0.23.54 改动验收（线路图多语言 / 原版字体演示）

已由专用服/RCON 验证：

- [x] 启动 0.23.54：`[transport] localisation loaded (6 locales, 486 keys)`（zh/en 486 键，es/fr/pt/ru 各 109 键，补上 `transport.ui.done` 与 9 个 `transport.railmap.*` 键）
- [x] `Transport system version` → `mod transport 0.23.54 · protocol 11`

离线演示（不依赖游戏客户端）：

- [x] `powershell -NoProfile -ExecutionPolicy Bypass -File tools\demo\build_demo.ps1` 生成 6 种语言界面图，文字使用原版 ascii/accented/nonlatin_european 位图字体 + Unifont 回退；空格宽度与原版一致（4 像素）
- [x] 空格修复：位图网格中的空白空格会被 space provider（advance 4）覆盖

待客户端实机确认：

- [ ] 语言设为 es_es / fr_fr / pt_br / ru_ru 时，按 V 的线路图标题、提示、按钮与悬停提示显示对应语言（不再回退英文）
- [ ] 地图画按钮 `取得地图画` 的提示与上述一致

## 0.23.53 改动验收（V 键线路图改版 / 世界内地图画）

已由专用服/RCON 验证：

- [x] 启动 0.23.53：`[transport] localisation loaded (6 locales, 486 keys)`、`[transport] ready (version=0.23.53, protocol=11, ...)`、
      `[transport] command tree check ok (30599 bytes, 1189 argument nodes, all vanilla)`，日志无 ERROR / Exception
- [x] `Transport system version` → `mod transport 0.23.53 · protocol 11`；`Transport method rail` 列出 `map [line] make a wall map`
- [x] `Transport method rail map` / `map rail_7c0`（RCON 控制台不是玩家）→ `This command must be run by a player.`（命令节点存在、分发到 `railMapArt`）
- [x] `Transport method rail info rail_7c0` 仍正常（140 点 / 未锁存 / 站点 0）
- 注：地图画生成需要真实玩家（`railMapArt` 用 `source.getPlayer()`），专用服 RCON 无法走到生成分支，见下方待实机项

待客户端实机确认：

- [ ] 按 **V** 打开的线路图不再是列表分页：画布上按**地铁线路图**样式绘制当前维度全部线路（水平/竖直/45° 折线拐弯、站点圆环、站名标签）；
- [ ] 原来上/下翻页键方向反了的问题一并消失（新界面用滚轮缩放 + 拖动平移）；
- [ ] 当前可前往的线路和站点**亮色**，不可前往的线路与站点**变暗**；暗站不响应点击、悬停提示「当前不可前往」；
- [ ] 在 A 站点击前往 A 站不会瞬移错站（前往命令仍走 `Transport method rail go`，由服务器按方向/环线规则判定）；
- [ ] 点击亮色站名可发车前往；滚轮以鼠标为中心缩放（0.5~12 倍），左键拖动平移，松开不误触站点点击；「重置视图」按钮复位；
- [ ] 底部「取得地图画」按钮可用；`/Transport method rail map [线路]` 得到一张地图，放进**物品展示框**后墙上显示线路图，且图案不会被原版地图刷新覆盖（地图为 locked）；地图画配色仅限原版地图 256 色调色板；
- [ ] 地图画（128×128 像素）能辨认线路走向、各线路颜色和站点圆点（**不含文字**：128 像素放不下站名）；布局自动按线路范围缩放居中，过长线路会变细。

## 0.23.52 改动验收（到站停车位置 / 高速行驶声）

待客户端实机确认：

- [ ] 到站停车：车停在站点方块中心附近（误差 ≤ 0.2 格），不再停在站点 2 格前
- [ ] 高速（如 70 格/秒）进站仍能减速停稳、不越过站点、不瞬移
- [ ] 进站软刹在所有速度下生效（低速也不会冲过站点）
- [ ] 高速行驶有矿车行驶声（只自己听到、音量随速度增大、约 1.5 秒一次），低速安静
- [ ] 坡道上不叠播额外行驶声（仍用原版矿车音效）
- [ ] 到站后行驶声自然消失，到站提示铃保留

## 0.23.51 改动验收（地铁线路图风格站点）

待客户端实机确认：

- [ ] 普通站：白色圆心 + 线路色圆环 + 深色外描边（圆点，不再是方块）
- [ ] 换乘站：更大的白底黑圈，每条线路的站点圆点都按此样式
- [ ] 可前往站点外圈保留亮绿提示，整体不遮挡线路与站名
- [ ] 低缩放（0.3~0.4 px/格 附近）圆点仍清晰可辨

## 0.23.50 改动验收（地图/音频/本地化/到站）

已由专用服/RCON 验证：

- [x] 启动 0.23.50：476 key（中英一致）、`command tree check ok (30580 bytes, 1188 argument nodes, all vanilla)`，
      日志无 ERROR / Exception
- [x] `Transport method rail list` 返回 7 条线路；`info rail_7c0` 返回 140 点 / 未锁存 / 站点 0

待客户端实机确认（均为客户端渲染/音效，专用服无法验证）：

- [ ] **线路条纹卡顿**：4~8 px/格 与 x0.4 拖动/缩放地图时不再掉帧（同方向连续小段合并为一次 fill，
      横/竖直线一次 fill，x0.4 以下抽稀步长 16）
- [ ] **航路图开启时图标有贴图**：打开地图叠加层后齿轮/图层/画线/类型/告示牌/画线选项图标仍显示
      （`MapButton.renderAbove` 现在同时重画图标）
- [ ] **换乘站白圈包住全部站台**：复线/换乘站每个线路方块都有白圈（原来只包第一个主点）
- [ ] **运行声音**：自动驾驶行驶时不再额外三连播 MINECART_INSIDE（只保留原版矿车音与到站铃）
- [ ] **设置界面开关**：英文客户端显示 `label: ON/OFF`，中文客户端显示 `label：开/关`
- [ ] **方向箭头**：每条线只在线路数据真正起点/终点各显示一个箭头（不在屏幕边缘、不随裁剪闪现）
- [ ] **A 站 → A 站不瞬移**：同站同名/绑定复线时点前往本站不再被吸到另一站台（到站就地停车）
- [ ] **悬停卡片格数**：显示整条线路总长（`总长 N 格 · 方向`），不再只算屏幕可见部分
- [ ] **虚线低缩放**：x0.4 附近草图虚线自动显示为实线，放大回 ≥0.6 px/格 恢复虚线

## 已由专用服/RCON 验证

- [x] 启动 0.21.5：367 key、`command tree check ok (30269 bytes, 1183 argument nodes, all vanilla)`

## 待客户端实机确认（0.21.5）

- [ ] **未设目的站不上车就走**：坐上矿车后车保持静止，行动条提示 `station goto`；设了目的站才发车
- [ ] `railDriveWithoutDestination=true` 时恢复"上车即沿线开"
- [ ] **下坡不飞出轨**：连续下坡 + 坡底转弯处车贴着轨道走
- [ ] 到站停车（0.21.4：线段穿越判定，高速也能停住）仍正常

## 需要客户端实机验证

- [ ] 复线双轨站点、站名阈值、站点大小、枕木、悬停两条一起高亮、标签反色
- [ ] 岔路按方向走、站点合并、终点站折返、掉落/抽搐已修

## 已由专用服/RCON 验证（0.20.13）

- [x] **绑定共用颜色**：先 `color A #FF6600` → `bind A B` → 两端都 `#FF6600`；
      `color B #33CC66` → A 一起变；`color A reset` → 两端回默认；
      无颜色绑定后 `color B AA00FF` → 两端 `#AA00FF`
- [x] `unbind` 后颜色保留、不再联动
- [x] 启动 0.20.13：330 key、`command tree check ok (30075 bytes)`

## 已由专用服/RCON 验证（0.20.12）

- [x] 启动 0.20.12，330 key；`command tree check ok (30075 bytes)`（新增 station 子命令后仍可同步）
- [x] **站点**：`station add` 站到线路旁 12 格内 → 「Railway line rail_83e4: station 丁站 set at (120, 100)」；
      `station list` 列出 3 个站点；`station remove` 删除；**重启服务器后站点仍在**
- [x] 站点支持**中文线路名**（`station add 南线 丁站`）与"太远拒绝"（12 格外提示）
- [x] `station list` 输出顺序按添加顺序；同名站点会覆盖（`add 甲站` 两次只留一个）
- [x] 线路改名/方向/锁存/颜色/绑定都不会丢站点

## 待客户端实机确认（0.20.12）

- [ ] 地图上站点显示为小方块 + 名字（放大 ≥0.35 px/格）
- [ ] 箭头：缩放 < `railArrowMinZoom`（默认 2.0 px/格）不显示；放大后 8~12px；短线也有箭头
- [ ] 悬停判定：线宽变大后压在线边上也能触发高亮

## 需要客户端实机验证

- [ ] 地图上给铁路线改名成中文后，`/Transport drawing railline dir 名字` 直接可用（含 Tab 补全）
- [ ] 双向绑定缩小合并、自定义颜色、线路名（中文）显示
- [ ] 岔路按方向走、自动驾驶车速、上坡
- [ ] 画线：Ctrl+左键点标记、顶点小点、四个画线开关、告示牌随画图开关、右键收线、放大悬停不卡
- [ ] F1、画图模式默认关、图层名称、画线维度、面悬停与名称
- [ ] 图层拆分、设置两页、悬停铁路线 R/F/L/Delete
- [ ] 矿车弯/坡前减速、未通电动力轨停车
- [ ] 船自动航行最后一段进港、ETA 行动条、客户端平滑；乐魂飞行 16 格/秒

## 已知限制

- 画线/命名航线没有维度字段（所有维度显示）
- 协议不做向下兼容（客户端与服务端必须同版本）；自 0.23.59 起进服握手会在版本/协议不一致时断开并提示，不再静默错乱
- 矿车最大速度受原版物理 1.5 格/刻钳制，靠服务端直接推进突破
- 录制航线采样点必须保留小数坐标
