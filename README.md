# Transport（船司泊特）

[![build](https://github.com/CNSJfox/transport/actions/workflows/build.yml/badge.svg)](https://github.com/CNSJfox/transport/actions/workflows/build.yml)
[![release](https://img.shields.io/github/v/release/CNSJfox/transport?label=release)](https://github.com/CNSJfox/transport/releases)
[![license](https://img.shields.io/badge/license-MIT-green.svg)](LICENSE)

> 一个**不传送**的 Minecraft 交通模组：港区与航线、自动航行的船、快乐恶魂空港、铁路线与矿车自动驾驶、站点导航、地铁风线路图、墙面线路图地图画和手绘图层。

适配 **Minecraft 26.1.2**，Fabric Loader ≥ 0.19.2，Fabric API 0.155.3+26.1.2，**Java 25**。

<p align="center">
  <img src="docs/demo/mapart_preview_4x4.png" width="430" alt="墙面地图画预览（4×4）">
  <img src="docs/screenshots/04-autopilot-sailing.png" width="430" alt="自动航行">
</p>

## 功能

- **港口与航运**：登记海港、编辑范围、录制航线、自动航行、区块预加载、中继点换线与航线编辑员权限。
- **空港与快乐恶魂**：创建空港、设置停机点，由服务器自动驾驶快乐恶魂起降与巡航。
- **铁路线与矿车**：扫描整条连通铁轨建线、设站、锁存、自定义颜色、复线绑定、环线与终点折返；支持自动驾驶调速、逐站报站、到站停靠与目的站直达。
- **线路图与导航**：按 `V` 打开地铁风线路图，支持缩放/平移、可达/不可达区分、所在站高亮与跨线寻路导航；点击站名即可前往。
- **Xaero 地图叠加层**：在 Xaero 世界地图上显示铁路线、站点与线路名，并与 `V` 键共用可达规则；换乘站始终显示交叠圆环图标（尺寸固定、支持方形皮肤），普通站随缩放切换（合并图标 / 分线独立站点）。
- **墙面地图画**：在墙上左键选两个对角点（每边 1~10 格）→ 框选要显示的线路范围 → 客户端渲染中文站名后用**包裹**一次铺满整面展示框；Minecraft 原版点阵字体、浅色地铁图风格、普通站藏青粗环空心底、换乘站交叠圆环+线路色方块（与 V/M 同步）、图例去重并按范围筛选、取下整组清除。
- **手绘与区划**：海港 / 空港 / 人行 / 铁路 / 告示 / 区划图层、钢笔式画线与撤回、闭合区划自动填充与进出提示。
- **多人友好**：六语言（简中 / 英文 / 法语 / 俄语 / 西班牙语 / 巴西葡语）；原版客户端可进服并执行指令；未安装客户端模组时 HUD 文本由服务端本地化后发送；客户端/服务端版本握手保护（协议 **13**）。

## 安装

从 [Releases](https://github.com/CNSJfox/transport/releases) 下载对应版本的两个文件之一：

| 文件 | 装在哪 | 说明 |
|---|---|---|
| `transport-<版本>.jar` | 玩家客户端 `mods/` | 客户端伙伴包：包含地图/线路图/画线界面，并**内嵌服务端模组**，单人可直接使用 |
| `transport-server-<版本>.jar` | 专用服务器 `mods/` | 纯服务端 |

- **两端版本必须一致**。自 0.23.59 起进服时会自动互报版本；旧客户端连新服务端、新客户端连旧服务端、或协议不一致会直接断开并提示更新。
- 只装服务端时，**纯原版客户端**仍可正常进服并使用全部指令（地图/线路图等界面功能需要客户端包）。
- 可选：安装 Xaero's World Map / Xaero's Minimap 以显示地图叠加层。
- 启动时请确保 `mods/` 里只保留一个版本的 `transport-*.jar`。

## 快速上手

根指令是 `/Transport`（大写 T）。游戏内输入 `/Transport help` 查看分层帮助，或点 [docs/COMMANDS.md](docs/COMMANDS.md) / [docs/GUIDE.md](docs/GUIDE.md)。

```mcfunction
/Transport help
/Transport method port list
/Transport method rail create 48 1号线
/Transport method rail station 中央车站
/Transport method rail go 中央车站
/Transport method rail map
```

- 日常铁路操作集中在 `/Transport method rail …`：`create`（沿脚下铁轨建线/更新）、`station`（设站）、`go`（设目的站）、`here`（文字导航）等。
- 墙壁地图画：按 `V` → 「取得地图画」→ 左键点墙面两个对角 → 拖动/缩放选择显示范围 → 生成后获得一个**包裹**；预先在墙上摆好空物品展示框，对**左上角展示框**使用包裹即可一次铺满。
- 完整命令、权限与参数说明见 [docs/COMMANDS.md](docs/COMMANDS.md)；从铺轨到乘车的入门流程见 [docs/GUIDE.md](docs/GUIDE.md)。

## 构建

需要 **JDK 25**：

```bash
./gradlew build
# Windows:
gradlew.bat build
```

产物位于 `build/libs/`：

- `transport-<version>.jar` — 客户端伙伴包（内嵌服务端模组）
- `transport-server-<version>.jar` — 纯服务端
- 对应 `-sources.jar`

CI 会在每个 push / pull request 上构建（见 `.github/workflows/build.yml`）；推送 `v*` 标签后会触发发布工作流，并把两个运行用 jar 附到 GitHub Release。

## 文档

| 文档 | 内容 |
|---|---|
| [docs/GUIDE.md](docs/GUIDE.md) | 使用指南：安装、港口/航线、铁路、线路图、地图画、画线 |
| [docs/COMMANDS.md](docs/COMMANDS.md) | 完整指令手册（权限、参数、示例） |
| [docs/RAILLINE.md](docs/RAILLINE.md) | 铁路线系统设计与协议说明 |
| [docs/TESTING.md](docs/TESTING.md) | 验收清单（服务端 RCON 与客户端实机验证记录） |
| [CHANGELOG.md](CHANGELOG.md) | 版本更新日志 |
| [docs/DEVELOPMENT.md](docs/DEVELOPMENT.md) | 开发/交接记录与架构踩坑归档 |

## 兼容性与限制

- 目标版本 **Minecraft 26.1.2 / Fabric**；不提供其他 Minecraft 版本。
- 客户端界面（`V` 键线路图、地面/地图叠加层、画线界面、墙面地图画包裹）需要客户端伙伴包；Xaero 地图叠加层还要求安装 Xaero 的小地图或世界地图模组。
- 本模组不会传送玩家或载具，所有自动驾驶都沿实际轨道/水路/空域移动。
- 地图画规模上限为每边 **10 格**；大尺寸地图请按物品名中的列/行放进相邻展示框。

## 作者与许可

作者：**CNSJfox**。  
本仓库以 **MIT License** 发布，见 [LICENSE](LICENSE)。
