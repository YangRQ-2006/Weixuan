// QNN HTP 执行核心（纯 C++，不依赖 JNI）—— App 与测试 CLI 共用。
//
// 设计取舍：
//  * 不链接 libQnnHtp.so，运行时 dlopen（库随 APK 放在 lib 目录）
//  * context binary 用 mmap 映射 + PERSISTENT_BINARY，避免把 1.7GB 再拷一份
//  * 一个 backend/device 上挂多个 context（TE / UNet / VAE 各一个 graph）
//  * 张量固定 shape、FLAT 布局，与 converter 导出的 NCHW 元素顺序一致
//    （已在真机与 PyTorch 对齐：UNet corr=1.00000、VAE corr=1.00000、TE corr=0.99999）
#ifndef WEIXUAN_QNN_CORE_H
#define WEIXUAN_QNN_CORE_H

#include <cstdint>
#include <string>

namespace wxqnn {

// 固定 shape（SD1.5 @ 512x512）
constexpr int kTeIds = 77;
constexpr int kEncDim = 77 * 768;
constexpr int kLatent = 4 * 64 * 64;
constexpr int kImage = 3 * 512 * 512;

// 超分（Real-ESRGAN x4）：512×512 → 2048×2048，可选出图后启用
constexpr int kEsrOut = 3 * 2048 * 2048;

// context binary 内的图名（由 qairt-converter 的输入文件名决定，勿随意改）
constexpr char kGraphTe[] = "te2_16";
constexpr char kGraphUnet[] = "unet_f16p";
constexpr char kGraphVae[] = "vae16";
constexpr char kGraphEsr[] = "esrgan_x4_512";

/** 一个已加载的 context binary + 已 retrieve 的 graph。 */
struct Graph;

/**
 * 引擎：持有一个 QNN backend 与 device，可加载多个 graph。
 * 非线程安全——所有调用必须在同一线程（HTP 图执行本身也是串行的）。
 */
class Engine {
 public:
  Engine() = default;
  ~Engine();

  Engine(const Engine&) = delete;
  Engine& operator=(const Engine&) = delete;

  /**
   * 打开后端。libDir 为 libQnnHtp.so 所在目录；skel 与 .cat 也在同一目录（CLI），
   * 或由 extraAdspDir 指定额外搜索目录（App：nativeLibraryDir + filesDir/npu_lib）。
   */
  bool open(const std::string& libDir, const std::string& extraAdspDir = "");

  /** 从 context binary 加载一个图；失败返回 nullptr。 */
  Graph* load(const std::string& ctxPath, const std::string& graphName);

  /** 释放单个 graph（context + mmap）。 */
  void unload(Graph* g);

  /** 释放 backend/device。 */
  void close();

  // ---- 图执行 ------------------------------------------------------------
  /** CLIP 文本编码：ids[77] (int32) -> enc[77*768] */
  bool runTe(Graph* g, const int32_t* ids, float* enc);

  /** UNet：enc[77*768] + ts[1] + sample[4*64*64] -> out[4*64*64] */
  bool runUnet(Graph* g, const float* enc, const float* ts, const float* sample, float* out);

  /** VAE 解码：latent[4*64*64] -> image[3*512*512] */
  bool runVae(Graph* g, const float* latent, float* image);

  /** Real-ESRGAN x4：image[3*512*512]（[0,1]）-> out[3*2048*2048] */
  bool runEsr(Graph* g, const float* image, float* out);

  const std::string& lastError() const { return lastError_; }

 private:
  bool setError(const char* what, uint64_t code);

  void* libHandle_ = nullptr;
  void* iface_ = nullptr;   // QNN_INTERFACE_VER_TYPE*（避免头文件泄漏到调用方）
  void* backend_ = nullptr;
  void* device_ = nullptr;
  void* logger_ = nullptr;
  std::string libDir_;
  std::string lastError_;
};

}  // namespace wxqnn

#endif  // WEIXUAN_QNN_CORE_H

