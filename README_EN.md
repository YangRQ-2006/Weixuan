[简体中文](README.md) · **English**

# WeiXuan (微玄)

**Run a large language model offline on your Android phone — and let it operate the phone for you.**

[![Platform](https://img.shields.io/badge/platform-Android%2014%2B%20%C2%B7%20arm64-3DDC84?logo=android&logoColor=white)](#supported-devices)
[![License](https://img.shields.io/badge/license-GPL--3.0-blue)](LICENSE)
[![Release](https://img.shields.io/github/v/release/YangRQ-2006/Weixuan)](https://github.com/YangRQ-2006/Weixuan/releases)

No network, no upload, no root. Inference runs on the Snapdragon Hexagon NPU, models are downloaded inside the app, and tools are called by the model as needed — reading the screen, tapping, typing, running commands, generating images. All of it happens on-device.

| Chat | Tool calling |
|:---:|:---:|
| <img src="docs/Screenshots/weixuan-demo.gif" width="260" alt="Chat with the on-device model"> | <img src="docs/Screenshots/weixuan-demo-tools.gif" width="260" alt="Model calling tools to operate the phone"> |

## Screenshots

| Home | Tools |
|:--:|:--:|
| <img src="docs/Screenshots/home.png" width="250" alt="Home"> | <img src="docs/Screenshots/tools.png" width="250" alt="Tool capabilities"> |
| Type a task in the input box | Built-in tools listed by category, called on demand |

| Model market | Local inference server |
|:--:|:--:|
| <img src="docs/Screenshots/model-market.png" width="250" alt="Model market"> | <img src="docs/Screenshots/local-server.png" width="250" alt="Local inference server"> |
| Downloadable models by tier, with size and measured speed | OpenAI-compatible endpoint, LAN binding and API key |

---

## Features

### Inference

- **NPU first**: four generations of Hexagon HTP backends (v73 / v75 / v79 / v81) are bundled; unsupported devices fall back to CPU automatically
- **Self-built runtime**: a standalone process cross-compiled from llama.cpp, talking to the app over an OpenAI-compatible interface
- **Backend fallback chain**: a failed backend is remembered and skipped for 10 minutes, then the app tries HTP → Vulkan → CPU in order
- **KV prefix reuse**: follow-up turns in the same session usually need only a few dozen milliseconds of prefill
- **On-demand tool loading**: 12 core tools stay resident, the rest are fetched by the model through `find_tools`, cutting tool definitions from ~6100 to ~1500 tokens

### Agent

- **About 60 built-in tools**, exposed only when the matching permission is granted
- **Screen reading and control** via the accessibility service: tap, long-press, swipe, type, back
- **System APIs first**: alarms, timers, Wi-Fi, Bluetooth and brightness go through system interfaces instead of walking through settings screens
- **Failure cutoff**: a tool that fails twice in a row is withdrawn for the rest of the turn, so the model explains the failure and offers an alternative instead of retrying forever
- **Compression without amnesia**: context compaction carries the last 8 executed actions, so a small model does not repeat work it already finished
- **Terminal and Linux**: built-in shell plus a PRoot Debian environment, no root required
- **Built-in browser**, **MCP extensions**, **personas and long-term memory**

### Creation

- **On-device image generation**: Stable Diffusion 1.5 UNet on the Hexagon NPU, DreamShaper 8 with DPM++ 2M Karras, about 16 s per 512² image once warm
- **Upscaling**: Real-ESRGAN x4 to 1024² / 2048², with 1:1, 4:3, 3:4, 16:9 and 9:16 output ratios
- **Model market**: 9 text models and the image weights download in-app, with mirror speed tests, resumable transfers and SHA-256 verification

### Other

- KaTeX-rendered math, soft-wrapped code blocks, Markdown preview, sentence-by-sentence read-aloud
- Xiaomi HyperOS dynamic island status for running tasks
- In-app update check that downloads and hands the APK to the system installer

---

## Supported Devices

**Android 14 (API 34) or newer, arm64-v8a.**

| Backend | Hardware | Status |
|---------|----------|--------|
| **HTP (NPU)** | Snapdragon 8 series, HTP v73 / v75 / v79 / v81 | Recommended; v79 verified |
| CPU | Any arm64 device | Works, roughly one third the NPU speed |
| Vulkan (GPU) | Adreno | Experimental; garbled text output, not recommended |

Memory matters more than the chip model. The app checks available memory before loading and refuses rather than freezing the phone:

| Model size | Available memory | 16 GB device |
|------------|------------------|--------------|
| 0.6B – 1.7B | 1 – 2 GB | Easy |
| 4B (recommended) | ~4 GB | Usually fine |
| 8B | ~6 GB | Clear background apps first |

### Root is not required

| Capability | Without root |
|------------|--------------|
| Inference, chat, memory, browser, file tools | Fully available |
| Screen reading and tapping | Fully available (accessibility service) |
| Terminal and Linux environment | Fully available (PRoot, userspace) |
| Model download and management | Fully available |
| Contacts, SMS, calls, gallery, system settings (~27 tools) | Require root; hidden automatically when unavailable |
| System assistant takeover, XiaoAI hook | Requires LSPosed; optional |

See [`docs/COMPATIBILITY.md`](docs/COMPATIBILITY.md) for the full device matrix, HTP generation table and quantization whitelist.

---

## Install

Download the latest APK from [Releases](https://github.com/YangRQ-2006/Weixuan/releases):

```bash
adb install -r WeiXuan-v0.0.8-arm64-v8a.apk
```

Or build it yourself — see [Building](#building).

## Quick Start

**1. Grant permissions** — Settings → Permissions. The **accessibility service** is required for anything that operates the phone. Other tools stay invisible until their permission is granted.

**2. Download a model** — Settings → Local model → Model market. Start with **Spark-X2.5-4B · Q4_K_M (2.42 GB)**.

You can also import a `.gguf` by placing it in `Android/data/cn.yangrq.weixuan/files/models/`.

**3. Load it** — the first load takes 6–25 s depending on storage speed and device temperature.

**4. Talk to it**:

- `What time is it?` — plain Q&A
- `Open WeChat` — needs the accessibility service
- `Set a 25 minute timer` — goes through the system API
- `What's on screen?` — reads the view hierarchy

Each reply shows live tok/s and first-token latency.

---

## Models

Nine text models in the in-app market (sizes are measured):

| Model | Size | Notes |
|-------|------|-------|
| **Spark-X2.5-4B · Q4_K_M** | 2.42 GB | **Recommended.** Agent-tuned, sliding-window attention keeps long contexts fast; 17.4 tok/s measured |
| Qwen3-4B · Q4_K_M | 2.38 GB | Balanced generalist, 80%+ tool-call accuracy |
| Qwen3-VL-4B-Instruct · Q4_K_M | 2.38 GB (+0.43 GB vision tower) | The only multimodal entry; understands screenshots and images |
| Qwen3.5-4B · Q4_K_M (MTP) | 2.70 GB | Hybrid architecture with an MTP speculative head |
| Qwen3-1.7B · Q4_K_M | 1.06 GB | Lightweight chat; not suitable for multi-step GUI tasks |
| Qwen3-0.6B · Q4_K_M | 0.38 GB | Smallest; for verifying the pipeline |
| Qwen3-8B · Q4_K_M | 4.80 GB | Best balance in the 8B tier |
| DeepSeek-R1-0528-Qwen3-8B · Q4_K_M | 4.79 GB | Strongest reasoning; long thinking chains slow it down |
| Qwen3.5-9B · Q4_K_M (MTP) | 5.60 GB | High-end hybrid; needs a large-memory device |

Selection criteria: standard dense architecture, Q4_K_M single file under 5.6 GB, working download mirrors. MoE and linear-attention models were measured and excluded — the former cannot stream feasibly on a phone, the latter use operators outside the HTP whitelist.

Image weights (DreamShaper 8, about 2.06 GB, plus 105 MB Real-ESRGAN) download from the image section of the same market.

---

## Performance

Measured on a 16 GB Xiaomi device (Snapdragon 8 Elite Gen 5 / Hexagon NPU); values vary with prompt length and device temperature:

| Metric | Measured |
|--------|----------|
| Decode (Spark-X2.5-4B) | 14–18 tok/s depending on context length |
| Decode (Qwen3-4B) | 6–15 tok/s |
| Prefill | 700–900 tok/s; 0.5 s when the KV prefix hits |
| First model load | 6–25 s |
| Memory (4B) | about 2.9 GB (weights + KV) |
| Image generation (512²) | about 16 s warm, +1.5 s to upscale |

Decode is capped by memory bandwidth: a 4B model streams about 3 GB of weights per token, and this device sustains roughly 45 GB/s — close to 60% of the LPDDR5X peak. Adding threads or pinning cores does not help (measured 4% slower). What actually improves latency is fewer turns, KV prefix reuse, and a shorter context.

---

## Local API Server

Once a model is loaded, WeiXuan exposes an OpenAI-compatible server locally, usable by other apps on the device or by machines on the same LAN:

```bash
curl http://127.0.0.1:18787/v1/models
curl http://127.0.0.1:18787/v1/chat/completions \
  -H 'Content-Type: application/json' \
  -d '{"messages":[{"role":"user","content":"Hello"}],"stream":false}'
```

Under **Settings → Local inference server** you can enable the server, change the port and slot count, and pick the bind scope (localhost by default; LAN mode requires an API key). A foreground service and watchdog keep it alive.

Extra slots do not multiply throughput: each slot allocates its own KV cache, so keep it at `1` for personal use. See [`docs/SERVER_MODE.md`](docs/SERVER_MODE.md) for details.

---

## FAQ

**Stuck on "loading local model"**
The first load of 2–4 GB takes 6–25 s. If it takes much longer, available memory is the usual cause — free up background apps or pick a smaller model.

**Model fails to load**
Check available memory first. The app refuses to load when memory is short, and also refuses to reload while charging at high temperature.

**It won't operate the phone**
Check that the accessibility service is enabled. Without it, the related tools are never sent to the model.

**Does it work offline?**
Yes, after the model is downloaded. Inference, tool calls and image generation are all local.

**The phone gets hot**
Repeated model loading is the main heat source, not inference itself. Avoid frequent unload/reload, or use a smaller model.

**Which model format is supported?**
GGUF, as long as the architecture is covered by the HTP operator whitelist.

---

## Building

```bash
./gradlew assembleDebug
# output: app/build/outputs/apk/debug/app-debug.apk
```

A release build needs your own keystore:

```bash
export WEIXUAN_RELEASE_STORE_FILE=/path/to/your.jks
export WEIXUAN_RELEASE_STORE_PASSWORD=...
export WEIXUAN_RELEASE_KEY_ALIAS=...
export WEIXUAN_RELEASE_KEY_PASSWORD=...
./gradlew assembleRelease
```

`assembleDebug` produces a debuggable, debug-signed APK — do not distribute it.

Requirements: Android Studio (AGP 9.3.2), Android NDK (version in `gradle/libs.versions.toml`), and at least 8 GB of RAM on the build machine.

```
app/src/main/kotlin/cn/yangrq/weixuan/
├── local/     local inference: model catalog, memory ledger, llama-server host, image engine
├── agent/     agent runtime: tool catalog, execution loop, context compaction
├── ui/        Compose UI
└── ...
app/src/main/jniLibs/arm64-v8a/
├── libllama*.so              llama.cpp runtime (including multimodal libmtmd)
├── libggml-htp-v*.so         Hexagon NPU backends (v73 / v75 / v79 / v81)
├── libggml-vulkan-adreno.so  Adreno GPU backend (experimental)
└── libproot_*.so             PRoot Linux support
```

Deeper design notes: [`docs/AGENT_RUNTIME.md`](docs/AGENT_RUNTIME.md), [`docs/LOCAL_MODEL.md`](docs/LOCAL_MODEL.md), [`docs/TECHNICAL.md`](docs/TECHNICAL.md).

---

## Acknowledgements and License

**Upstream**

- [Eta](https://github.com/Mangi-11/Eta) (GPL-3.0) — upstream base, a system-level AI assistant framework. WeiXuan's architecture and interaction model come from it

**Inference and generation**

- [llama.cpp](https://github.com/ggml-org/llama.cpp) (MIT) — inference engine, cross-compiled from source with the NDK
- [stable-diffusion.cpp](https://github.com/leejet/stable-diffusion.cpp) (MIT) — on-device image generation
- [Real-ESRGAN](https://github.com/xinntao/Real-ESRGAN) (BSD-3-Clause) — upscaling
- [KaTeX](https://github.com/KaTeX/KaTeX) (MIT) — math rendering, bundled in `assets/katex`
- Qualcomm GenieX / QAIRT (proprietary) — Hexagon NPU runtime; QNN libraries ship with the app under the Qualcomm AI Runtime SDK terms

**Terminal and system**

- [PRoot](https://github.com/termux/proot) v5.1.107.92 (GPL-2.0-or-later) — rootless Linux environment; sources are bundled in `assets/native-sources/`
- [talloc](https://github.com/talloc/talloc) (LGPL-3.0) · [libandroid-shmem](https://github.com/termux/libandroid-shmem) (BSD-3-Clause) — PRoot dependencies
- [libxposed](https://github.com/libxposed/api) (Apache-2.0) · [DexKit](https://github.com/LuckyPray/DexKit) (Apache-2.0) · [HiddenApiBypass](https://github.com/LSPosed/HiddenApiBypass) (Apache-2.0) — LSPosed module support

**UI and libraries**

- [Miuix](https://github.com/YuKongA/miuix) (Apache-2.0) — Compose component library, the bulk of the UI
- [multiplatform-markdown-renderer](https://github.com/mikepenz/multiplatform-markdown-renderer) (Apache-2.0) — Markdown rendering
- [Tabler Icons](https://github.com/tabler/tabler-icons) (MIT) — icons
- [google-ai-edge/gallery](https://github.com/google-ai-edge/gallery) (Apache-2.0) — basis for the model management UI
- AndroidX, Jetpack Compose, Room, DataStore, OkHttp, kotlinx, commons-compress (Apache-2.0) · XZ for Java (public domain)

**Models and weights** (not distributed with the repo; downloaded by the user)

- [Qwen3](https://github.com/QwenLM/Qwen3) (Apache-2.0)
- [DreamShaper](https://huggingface.co/Lykon/DreamShaper) / Stable Diffusion 1.5 (CreativeML OpenRAIL-M)

Full component list and license texts: [`docs/THIRD_PARTY_NOTICES.md`](docs/THIRD_PARTY_NOTICES.md).

### License

Copyright (C) 2026 YangRQ-2006

Released under the [GNU General Public License v3.0](LICENSE), matching upstream Eta. You may use, modify and redistribute it, including commercially, provided you make the complete corresponding source available and license derivative works under the same terms.
