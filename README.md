**简体中文** · [English](README_EN.md)

# 微玄 WeiXuan

**在 Android 手机上离线运行大模型，并让它自己操作手机完成任务。**

[![Platform](https://img.shields.io/badge/platform-Android%2014%2B%20%C2%B7%20arm64-3DDC84?logo=android&logoColor=white)](#支持的设备)
[![License](https://img.shields.io/badge/license-GPL--3.0-blue)](LICENSE)
[![Release](https://img.shields.io/github/v/release/YangRQ-2006/Weixuan)](https://github.com/YangRQ-2006/Weixuan/releases)

不联网、不上传、不需要 root。推理跑在骁龙的 Hexagon NPU 上，模型在应用内下载，工具由模型按需调用——读屏、点按、输入、执行命令、生成图片，全部发生在设备本地。

| 对话 | 工具调用 |
|:---:|:---:|
| <img src="docs/Screenshots/weixuan-demo.gif" width="260" alt="与本地模型对话"> | <img src="docs/Screenshots/weixuan-demo-tools.gif" width="260" alt="模型调用工具操作手机"> |

## 界面

| 首页 | 工具能力 |
|:--:|:--:|
| <img src="docs/Screenshots/home.png" width="250" alt="首页"> | <img src="docs/Screenshots/tools.png" width="250" alt="工具能力"> |
| 直接在输入框下达任务 | 内建工具按类别列出，由模型按需调用 |

| 模型市场 | 本地推理服务器 |
|:--:|:--:|
| <img src="docs/Screenshots/model-market.png" width="250" alt="模型市场"> | <img src="docs/Screenshots/local-server.png" width="250" alt="本地推理服务器"> |
| 按档位列出可下载模型，标注体积与实测速度 | OpenAI 兼容接口，可切换局域网绑定与 API Key |

---

## 特性

### 推理

- **NPU 优先**：Hexagon HTP v73 / v75 / v79 / v81 四代后端已打包，不支持的设备自动回退 CPU
- **自建运行时**：由 llama.cpp 交叉编译的独立进程，通过 OpenAI 兼容接口与 App 通信
- **后端降级链**：启动失败会记录是哪个后端出的错，10 分钟内不再重试，并按 HTP → Vulkan → CPU 依次换用
- **KV 前缀复用**：同一会话后续轮次的 prefill 通常只有几十毫秒
- **工具按需加载**：常驻 12 个核心工具，其余由模型用 `find_tools` 现查现挂，工具说明从约 6100 token 降到约 1500

### 智能体

- **约 60 个内建工具**，按已授予的权限动态下发；未授权的工具模型看不到
- **读屏与操作**：无障碍服务读取控件树，执行点击、长按、滑动、输入、返回
- **系统 API 优先**：闹钟、计时器、Wi-Fi、蓝牙、亮度等请求直接走系统接口，不必绕进设置页逐层点按
- **失败止损**：同一个工具连续两次出错即在本轮收起，模型会改为说明原因、给出替代步骤，而不是无限重试
- **压缩不失忆**：上下文压缩时附上最近 8 步的机械执行记录，避免小模型忘记刚做完的操作而重复执行
- **终端与 Linux**：内置终端、PRoot Debian 环境（无需 root）
- **内置浏览器**、**MCP 扩展**、**角色与长期记忆**

### 创作

- **端侧生图**：Stable Diffusion 1.5 UNet 跑在 Hexagon NPU 上，DreamShaper 8 底模 + DPM++ 2M Karras 采样，512² 热态约 16 秒
- **超分**：Real-ESRGAN x4 补齐 1024² / 2048²，支持 1:1、4:3、3:4、16:9、9:16 五种比例
- **模型市场**：9 个文本模型与生图权重均可在应用内下载，下载前对镜像测速，断网可续传，落盘前校验 SHA-256

### 其他

- 数学公式（KaTeX 离屏渲染）、代码块折行、Markdown 预览、按句朗读
- 小米超级岛显示任务与保活状态
- 设置内检查更新，直接下载并调起系统安装器

---

## 支持的设备

**Android 14（API 34）及以上，arm64-v8a。**

| 后端 | 硬件 | 状态 |
|------|------|------|
| **HTP（NPU）** | 骁龙 8 系，HTP v73 / v75 / v79 / v81 | 推荐；v79 已实测 |
| CPU | 任意 arm64 设备 | 可用，速度约为 NPU 的三分之一 |
| Vulkan（GPU） | Adreno | 实验性；文本输出乱码，不建议使用 |

内存比芯片型号更关键——加载前会做预检，不足时直接拒绝而不是把手机拖进卡死：

| 模型规模 | 需要可用内存 | 16GB 机型 |
|----------|--------------|-----------|
| 0.6B ~ 1.7B | 1 ~ 2 GB | 轻松 |
| 4B（推荐区间） | 约 4 GB | 通常可满足 |
| 8B | 约 6 GB | 需先清理后台 |

### 需要 root 吗

不需要。这不是降级方案，是设计目标：

| 能力 | 无 root |
|------|---------|
| 推理、对话、记忆、浏览器、文件工具 | 完整可用 |
| 读屏与点按 | 完整可用（无障碍服务） |
| 终端与 Linux 环境 | 完整可用（PRoot 用户态方案） |
| 模型下载与管理 | 完整可用 |
| 联系人、短信、通话、相册、系统设置等约 27 个工具 | 需 root；未授权时自动隐藏 |
| 系统助手接管、小爱同学 hook | 需 LSPosed；可选增强 |

完整的机型矩阵、HTP 代际表与量化白名单见 [`docs/COMPATIBILITY.md`](docs/COMPATIBILITY.md)。

---

## 安装

从 [Releases](https://github.com/YangRQ-2006/Weixuan/releases) 下载最新 APK：

```bash
adb install -r WeiXuan-v0.0.8-arm64-v8a.apk
```

正式包使用项目证书签名，可直接覆盖安装旧版本并保留模型与聊天数据。若之前装的是自行构建的 debug 包，签名不同，需先卸载再安装。

也可以自行构建，见[开发者：构建](#开发者构建)。

## 快速开始

**1. 授予权限** — 设置 → 权限。要用手机操作类功能，必须开启**无障碍服务**；其余权限按需开启，未授权的工具不会下发给模型。

**2. 下载模型** — 设置 → 本地模型 → 模型市场，推荐 **Spark-X2.5-4B · Q4_K_M（2.42 GB）**。

也可以本地导入：把 `.gguf` 放进 `Android/data/cn.yangrq.weixuan/files/models/`。

**3. 加载** — 首次加载需要 6~25 秒，取决于存储速度与机身温度。

**4. 开始** — 回到对话页：

- `现在几点了` — 直接问答
- `帮我打开微信` — 需要无障碍权限
- `设一个 25 分钟的计时器` — 走系统 API
- `看看屏幕上有什么` — 读取控件树

回复下方会实时显示 tok/s 与首 token 延迟。

---

## 模型

应用内模型市场提供以下 9 个文本模型（体积为实测值）：

| 模型 | 体积 | 说明 |
|------|------|------|
| **Spark-X2.5-4B · Q4_K_M** | 2.42 GB | **首选**。Agent 专用调校，滑窗注意力让长上下文几乎不降速，本机实测 17.4 tok/s |
| Qwen3-4B · Q4_K_M | 2.38 GB | 通用均衡，工具调用准确率 80%+ |
| Qwen3-VL-4B-Instruct · Q4_K_M | 2.38 GB (+0.43 GB 视觉塔) | 唯一多模态条目，可理解截图与图片 |
| Qwen3.5-4B · Q4_K_M（MTP） | 2.70 GB | 混合架构，带 MTP 投机头 |
| Qwen3-1.7B · Q4_K_M | 1.06 GB | 轻量对话，不适合多步 GUI 任务 |
| Qwen3-0.6B · Q4_K_M | 0.38 GB | 最小体积，用于验证链路 |
| Qwen3-8B · Q4_K_M | 4.80 GB | 8B 档最均衡 |
| DeepSeek-R1-0528-Qwen3-8B · Q4_K_M | 4.79 GB | 8B 档推理最强，思考链会明显拉长耗时 |
| Qwen3.5-9B · Q4_K_M（MTP） | 5.60 GB | 高阶混合架构，需要大内存机型 |

入选标准：标准 dense 架构、Q4_K_M 单文件不超过 5.6 GB、下载源可用。MoE 与线性注意力模型已实测排除——前者在手机上流式读取不可行，后者的算子在 HTP 白名单之外。

生图权重（DreamShaper 8 全套约 2.06 GB、Real-ESRGAN 105 MB）在模型市场的生图分区单独下载。

---

## 性能

小米 16GB 机型（骁龙 8 Elite Gen 5 / Hexagon NPU）实测，随提示词长度与机身温度浮动：

| 项目 | 实测 |
|------|------|
| 解码速度（Spark-X2.5-4B） | 14 ~ 18 tok/s，取决于上下文长度 |
| 解码速度（Qwen3-4B） | 6 ~ 15 tok/s |
| 预填充 | 700 ~ 900 tok/s；命中 KV 前缀时可降至 0.5 秒 |
| 模型首次加载 | 6 ~ 25 秒 |
| 内存占用（4B） | 约 2.9 GB（权重 + KV） |
| 端侧生图（512²） | 热态约 16 秒，超分 +1.5 秒 |

解码的物理上限是内存带宽：4B 模型每生成一个 token 要读取约 3 GB 权重，本机带宽约 45 GB/s，已接近 LPDDR5X 峰值的六成——因此增加线程或绑大核都不会更快（实测反而慢约 4%）。真正能改善体感的是减少不必要的轮次、复用 KV 前缀、控制上下文长度。

---

## 本地 API 服务器

模型加载后，微玄会启动一个 OpenAI 兼容的本地服务，同机应用或局域网设备都能用标准接口调用：

```bash
curl http://127.0.0.1:18787/v1/models
curl http://127.0.0.1:18787/v1/chat/completions \
  -H 'Content-Type: application/json' \
  -d '{"messages":[{"role":"user","content":"你好"}],"stream":false}'
```

在 **设置 → 本地推理服务器** 中开启服务器模式、调整端口与并发槽数、切换绑定范围（默认仅本机 `127.0.0.1`；局域网模式强制要求 API Key）。服务带前台服务与看门狗保活，被系统杀掉会自动拉起。

多槽不等于多倍吞吐：每个槽位独立占用一份 KV 缓存，个人使用建议保持 `1`。完整说明与接入示例见 [`docs/SERVER_MODE.md`](docs/SERVER_MODE.md)。

---

## 常见问题

**一直显示「正在加载本地模型」**
首次加载 2~4 GB 需要 6~25 秒。超出这个时间仍未完成，多半是可用内存不足，清理后台或换更小的模型。

**模型加载失败**
优先检查可用内存。应用会在加载前预检，若提示内存不足请清后台；充电并高温时也会拒绝重载。

**模型不操作手机**
检查无障碍服务是否开启。未授权时相关工具不会出现在模型的工具列表里。

**能断网用吗**
下载模型之后可以。推理、工具调用、生图都在本地完成。

**手机发烫**
主要热源是反复加载模型，不是推理本身。避免频繁卸载重载，或换更小的模型。

**支持什么模型格式**
GGUF。也可以用「本地导入」加载自行转换的模型，但必须是 HTP 算子白名单覆盖的架构。

---

## 开发者：构建

```bash
./gradlew assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk
```

正式包需要自备 keystore：

```bash
export WEIXUAN_RELEASE_STORE_FILE=/path/to/your.jks
export WEIXUAN_RELEASE_STORE_PASSWORD=...
export WEIXUAN_RELEASE_KEY_ALIAS=...
export WEIXUAN_RELEASE_KEY_PASSWORD=...
./gradlew assembleRelease
```

`assembleDebug` 的产物带 `debuggable=true` 且使用调试签名，不要用于分发。

环境要求：Android Studio（AGP 9.3.2）、Android NDK（版本见 `gradle/libs.versions.toml`）、构建机内存建议 8 GB 以上。

```
app/src/main/kotlin/cn/yangrq/weixuan/
├── local/     本地推理：模型目录、内存账本、llama-server 托管、生图引擎
├── agent/     智能体运行时：工具清单、执行循环、上下文压缩
├── ui/        Compose 界面
└── ...
app/src/main/jniLibs/arm64-v8a/
├── libllama*.so            llama.cpp 运行时（含多模态 libmtmd）
├── libggml-htp-v*.so       Hexagon NPU 后端（v73 / v75 / v79 / v81）
├── libggml-vulkan-adreno.so  Adreno GPU 后端（实验性）
└── libproot_*.so           PRoot Linux 环境支持
```

更深入的设计说明见 [`docs/AGENT_RUNTIME.md`](docs/AGENT_RUNTIME.md)、[`docs/LOCAL_MODEL.md`](docs/LOCAL_MODEL.md)、[`docs/TECHNICAL.md`](docs/TECHNICAL.md)。

---

## 致谢与许可

**上游**

- [Eta](https://github.com/Mangi-11/Eta)（GPL-3.0）— 上游基座，系统级 AI 助手框架。微玄的架构与交互范式由此而来

**推理与生成**

- [llama.cpp](https://github.com/ggml-org/llama.cpp)（MIT）— 推理引擎，由其源码经 NDK 交叉编译
- [stable-diffusion.cpp](https://github.com/leejet/stable-diffusion.cpp)（MIT）— 端侧生图引擎
- [Real-ESRGAN](https://github.com/xinntao/Real-ESRGAN)（BSD-3-Clause）— 超分
- [KaTeX](https://github.com/KaTeX/KaTeX)（MIT）— 数学公式渲染，资源内置于 `assets/katex`
- Qualcomm GenieX / QAIRT（专有）— Hexagon NPU 运行时；QNN 运行库随应用分发，遵循 Qualcomm AI Runtime SDK 条款

**终端与系统**

- [PRoot](https://github.com/termux/proot) v5.1.107.92（GPL-2.0-or-later）— 无 root 的 Linux 环境；源码随 APK 内置于 `assets/native-sources/`
- [talloc](https://github.com/talloc/talloc)（LGPL-3.0）· [libandroid-shmem](https://github.com/termux/libandroid-shmem)（BSD-3-Clause）— PRoot 依赖
- [libxposed](https://github.com/libxposed/api)（Apache-2.0）· [DexKit](https://github.com/LuckyPray/DexKit)（Apache-2.0）· [HiddenApiBypass](https://github.com/LSPosed/HiddenApiBypass)（Apache-2.0）— LSPosed 模块能力

**界面与基础库**

- [Miuix](https://github.com/YuKongA/miuix)（Apache-2.0）— Compose 组件库，界面主体
- [multiplatform-markdown-renderer](https://github.com/mikepenz/multiplatform-markdown-renderer)（Apache-2.0）— Markdown 渲染
- [Tabler Icons](https://github.com/tabler/tabler-icons)（MIT）— 图标
- [google-ai-edge/gallery](https://github.com/google-ai-edge/gallery)（Apache-2.0）— 模型管理界面基础
- AndroidX、Jetpack Compose、Room、DataStore、OkHttp、kotlinx、commons-compress（Apache-2.0）· XZ for Java（Public Domain）

**模型与权重**（不随仓库分发，由用户自行下载）

- [Qwen3](https://github.com/QwenLM/Qwen3)（Apache-2.0）
- [DreamShaper](https://huggingface.co/Lykon/DreamShaper) / Stable Diffusion 1.5（CreativeML OpenRAIL-M）

完整组件清单与许可原文见 [`docs/THIRD_PARTY_NOTICES.md`](docs/THIRD_PARTY_NOTICES.md)。

### 许可

Copyright (C) 2026 YangRQ-2006

本项目以 [GNU General Public License v3.0](LICENSE) 发布，与上游 Eta 保持一致。你可以自由使用、修改和分发，包括商业用途；分发时需提供完整对应源码，衍生作品须以同一许可授权。
