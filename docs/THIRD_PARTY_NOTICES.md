# 第三方许可声明（THIRD PARTY NOTICES）

本项目以 [GNU General Public License v3.0](../LICENSE) 发布。

本文件列出微玄（WeiXuan）随 APK 分发的第三方组件、内置资源与构建期依赖，以及各自适用的许可。
许可原文中，随包分发的摘要文本位于 `app/src/main/assets/licenses/`，其余以各项目仓库为准。

## 一、随 APK 分发的原生库

| 库 | 来源 | 许可 |
|----|------|------|
| `libllama.so`、`libllama-common.so`、`libllama-server*.so`、`libmtmd.so`、`libggml.so`、`libggml-base.so`、`libggml-cpu*.so` | [llama.cpp](https://github.com/ggml-org/llama.cpp)，经 Android NDK 交叉编译 | MIT |
| `libggml-htp-v73/v75/v79/v81.so`、`libggml-hexagon-adapter.so`、`libggml-hexagon-htp.so` | Hexagon 后端，基于 ggml-hexagon 自行构建 | MIT |
| `libweixuan_sd.so` | [stable-diffusion.cpp](https://github.com/leejet/stable-diffusion.cpp)（含其内置的 patched ggml） | MIT |
| `libweixuan_qnn.so`、`libQnnHtp.so`、`libQnnHtpV81Skel.so`、`libQnnHtpV81Stub.so`、`libQnnSystem.so` | Qualcomm QNN (QAIRT) SDK | 专有；遵循 Qualcomm AI Runtime SDK 再分发条款 |
| `libqti_dsp_v1.so`、`libqti_dsp_v1_ndk.so`、`libcdsprpc_hex.so`、`libvmmem.so` | Qualcomm Hexagon SDK | 专有 |
| `libOpenCL.so` | [Khronos OpenCL ICD Loader](https://github.com/KhronosGroup/OpenCL-ICD-Loader) | Apache-2.0 |
| `android.hardware.common-V2-ndk.so` | Android Open Source Project（AIDL NDK 后端） | Apache-2.0 |
| `libproot_loader.so`、`libproot_exec.so` | [termux/proot](https://github.com/termux/proot) v5.1.107.92 | **GPL-2.0-or-later** |
| `libeta_pty.so` | [Eta](https://github.com/Mangi-11/Eta) | GPL-3.0 |
| `libomp.so` | LLVM OpenMP Runtime | Apache-2.0 WITH LLVM-exception |
| `libggml-vulkan-adreno.so` | Vulkan 后端，自行构建 | MIT |

`libggml-opencl-adreno.disabled` 为不参与打包的禁用文件。

### GPL / LGPL 源码提供

PRoot 及其依赖以 GPL-2.0-or-later / LGPL-3.0 分发，对应源码随 APK 一并提供：

- `app/src/main/assets/native-sources/proot.tgz` — PRoot v5.1.107.92 源码
- `app/src/main/assets/native-sources/talloc.tgz` — talloc 2.4.3 源码
- `app/src/main/assets/native-sources/shmem.tgz` — libandroid-shmem 0.7 源码
- `app/src/main/assets/native-sources/eta-native-build.tgz` — Eta 原生组件构建产物源码
- `scripts/native/*.patch`、`scripts/build-terminal-native.sh` — 对上述源码所作修改与构建脚本

许可原文摘录：`assets/licenses/proot-5.1.107.92.txt`（GPL-2.0）、`assets/licenses/talloc-2.4.3.txt`（LGPL-3.0）、`assets/licenses/libandroid-shmem-0.7.txt`（BSD-3-Clause）、`assets/licenses/GPL-3.0.txt`。

## 二、内置资源

| 资源 | 来源 | 许可 |
|------|------|------|
| `assets/katex/`（katex.min.js、katex.min.css、KaTeX_*.woff2） | [KaTeX](https://github.com/KaTeX/KaTeX) | MIT |
| 图标（以 `ImageVector` 内联于 `ui/design/tabler/`） | [Tabler Icons](https://github.com/tabler/tabler-icons) | MIT |
| `assets/builtin_skills/` | 本项目自有 | 随本项目许可 |
| `assets/npu/` | 本项目自建 QNN 上下文 | 随本项目许可 |

## 三、Kotlin / Java 依赖

| 组件 | 来源 | 许可 |
|------|------|------|
| Miuix（miuix-ui / blur / nav / preference） | [YuKongA/miuix](https://github.com/YuKongA/miuix) | Apache-2.0 |
| multiplatform-markdown-renderer | [mikepenz/multiplatform-markdown-renderer](https://github.com/mikepenz/multiplatform-markdown-renderer) | Apache-2.0 |
| libxposed api / service | [libxposed/api](https://github.com/libxposed/api) | Apache-2.0 |
| DexKit | [LuckyPray/DexKit](https://github.com/LuckyPray/DexKit) | Apache-2.0 |
| HiddenApiBypass | [LSPosed/HiddenApiBypass](https://github.com/LSPosed/HiddenApiBypass) | Apache-2.0 |
| AndroidX、Jetpack Compose、Material3、Room、DataStore、Lifecycle、Activity Compose | Android Open Source Project | Apache-2.0 |
| OkHttp、OkHttp SSE | [square/okhttp](https://github.com/square/okhttp) | Apache-2.0 |
| kotlinx-coroutines、kotlinx-serialization | [Kotlin](https://github.com/JetBrains/kotlin) | Apache-2.0 |
| commons-compress | [apache/commons-compress](https://github.com/apache/commons-compress) | Apache-2.0 |
| XZ for Java | [tukaani-project/xz](https://github.com/tukaani-project/xz) | Public Domain |
| org.json | [android-json](https://github.com/stleary/JSON-java) | Public Domain |

模型管理界面参考了 [google-ai-edge/gallery](https://github.com/google-ai-edge/gallery)（Apache-2.0）的组织方式。

## 四、模型与权重（不随仓库分发，由用户下载）

| 模型 | 许可 |
|------|------|
| Qwen3 / Qwen3.5 系列 | Apache-2.0 |
| Spark-X2.5-4B | 以其发布方（XHToken）声明为准 |
| DeepSeek-R1-0528-Qwen3-8B | MIT（DeepSeek-R1 系列） |
| DreamShaper 8 / Stable Diffusion 1.5 | CreativeML OpenRAIL-M（含使用限制，非 OSI 许可） |
| Real-ESRGAN | BSD-3-Clause |

上述权重均由用户在应用内或自行下载，微玄不随 APK 分发。

## 五、构建期依赖（不进入 APK）

Android Gradle Plugin、Gradle、Kotlin 编译器、Android NDK、CMake 等，均为 Apache-2.0 或各自的开源许可。

## 六、调研参考

[local-dream](https://github.com/xororz/local-dream)（CC BY-NC 4.0）：其 QNN 转换流程与 HTTP 接口设计在 NPU 生图调研阶段被参考，作者 xororz 于 2026-10-07 在 issue #327 中同意非商业用途下参考其实现。微玄的 QNN 引擎为独立实现，不桥接、不包含其代码。
