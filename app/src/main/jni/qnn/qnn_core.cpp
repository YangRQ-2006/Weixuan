#include "qnn_core.h"

#include <dlfcn.h>
#include <fcntl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

#include <climits>
#include <cstdarg>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <vector>

#include "QnnInterface.h"
#include "QnnTypes.h"
#include "QnnTensor.h"
#include "QnnGraph.h"
#include "HTP/QnnHtpDeviceConfigShared.h"
#include "System/QnnSystemInterface.h"
#include "System/QnnSystemContext.h"

#if defined(__ANDROID__)
#include <android/log.h>
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "WeiXuanQNN", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "WeiXuanQNN", __VA_ARGS__)
#else
#define LOGI(...) fprintf(stderr, __VA_ARGS__)
#define LOGE(...) fprintf(stderr, __VA_ARGS__)
#endif

namespace wxqnn {
namespace {

void logCallback(const char* fmt, QnnLog_Level_t level, uint64_t timestamp, va_list args) {
  (void)timestamp;
  const char* tag = level <= QNN_LOG_LEVEL_ERROR   ? "E"
                    : level == QNN_LOG_LEVEL_WARN  ? "W"
                    : level == QNN_LOG_LEVEL_INFO  ? "I"
                                                   : "V";
#if defined(__ANDROID__)
  // App 里 stderr 不进 logcat，直接走 __android_log_vprint
  int prio = level <= QNN_LOG_LEVEL_ERROR   ? ANDROID_LOG_ERROR
             : level == QNN_LOG_LEVEL_WARN  ? ANDROID_LOG_WARN
             : level == QNN_LOG_LEVEL_INFO  ? ANDROID_LOG_INFO
                                            : ANDROID_LOG_VERBOSE;
  __android_log_vprint(prio, "WeiXuanQNN", fmt, args);
#else
  fprintf(stderr, "[QNN %s] ", tag);
  vfprintf(stderr, fmt, args);
  fputc('\n', stderr);
#endif
}

/** metadata 里的 name / dimensions 指向内部内存，必须深拷贝。 */
Qnn_Tensor_t deepCopyTensor(const Qnn_Tensor_t& src) {
  Qnn_Tensor_t d = src;
  switch (src.version) {
    case QNN_TENSOR_VERSION_1:
      d.v1.name = strdup(src.v1.name ? src.v1.name : "");
      if (src.v1.rank > 0 && src.v1.dimensions) {
        auto* p = new uint32_t[src.v1.rank];
        memcpy(p, src.v1.dimensions, sizeof(uint32_t) * src.v1.rank);
        d.v1.dimensions = p;
      } else {
        d.v1.dimensions = nullptr;
      }
      break;
    case QNN_TENSOR_VERSION_2:
      d.v2.name = strdup(src.v2.name ? src.v2.name : "");
      if (src.v2.rank > 0 && src.v2.dimensions) {
        auto* p = new uint32_t[src.v2.rank];
        memcpy(p, src.v2.dimensions, sizeof(uint32_t) * src.v2.rank);
        d.v2.dimensions = p;
      } else {
        d.v2.dimensions = nullptr;
      }
      d.v2.isDynamicDimensions = nullptr;
      break;
    default:
      break;
  }
  return d;
}

/** 把描述符变成可执行张量：补上方向与客户端缓冲。 */
Qnn_Tensor_t makeExecutable(const Qnn_Tensor_t& desc, Qnn_TensorType_t type, void* data,
                            uint32_t bytes) {
  Qnn_Tensor_t t = desc;
  switch (t.version) {
    case QNN_TENSOR_VERSION_1:
      t.v1.type = type;
      t.v1.memType = QNN_TENSORMEMTYPE_RAW;
      t.v1.clientBuf.data = data;
      t.v1.clientBuf.dataSize = bytes;
      break;
    case QNN_TENSOR_VERSION_2:
      t.v2.type = type;
      t.v2.memType = QNN_TENSORMEMTYPE_RAW;
      t.v2.clientBuf.data = data;
      t.v2.clientBuf.dataSize = bytes;
      break;
    default:
      break;
  }
  return t;
}

const char* tensorName(const Qnn_Tensor_t& t) {
  if (t.version == QNN_TENSOR_VERSION_1) return t.v1.name;
  if (t.version == QNN_TENSOR_VERSION_2) return t.v2.name;
  return "";
}

bool tensorMatches(const Qnn_Tensor_t& t, Qnn_DataType_t dtype, uint64_t elemCount,
                   const char* who) {
  const Qnn_DataType_t gotType = t.version == QNN_TENSOR_VERSION_1 ? t.v1.dataType : t.v2.dataType;
  const uint32_t rank = t.version == QNN_TENSOR_VERSION_1 ? t.v1.rank : t.v2.rank;
  const uint32_t* dims = t.version == QNN_TENSOR_VERSION_1 ? t.v1.dimensions : t.v2.dimensions;
  uint64_t n = 1;
  for (uint32_t i = 0; i < rank; ++i) n *= dims[i];
  if (gotType != dtype || n != elemCount) {
    LOGE("%s 不匹配：实际 dtype=%d elem=%llu，期望 dtype=%d elem=%llu", who, (int)gotType,
         (unsigned long long)n, (int)dtype, (unsigned long long)elemCount);
    return false;
  }
  return true;
}

/** 用 QnnSystem 解析 context binary，取出图的输入/输出张量描述（含 id，执行时必须匹配）。 */
bool readGraphMeta(const std::string& libDir, const void* buf, size_t size,
                   const std::string& graphName, std::vector<Qnn_Tensor_t>* ins,
                   std::vector<Qnn_Tensor_t>* outs, std::string* err) {
  std::string sysPath = libDir + "/libQnnSystem.so";
  void* h = dlopen(sysPath.c_str(), RTLD_NOW | RTLD_LOCAL);
  if (!h) {
    *err = "dlopen libQnnSystem.so failed: " + std::string(dlerror() ? dlerror() : "?");
    return false;
  }
  auto getProviders =
      reinterpret_cast<Qnn_ErrorHandle_t (*)(const QnnSystemInterface_t***, uint32_t*)>(
          dlsym(h, "QnnSystemInterface_getProviders"));
  if (!getProviders) {
    *err = "QnnSystemInterface_getProviders not found";
    dlclose(h);
    return false;
  }
  const QnnSystemInterface_t** providers = nullptr;
  uint32_t count = 0;
  if (getProviders(&providers, &count) != QNN_SUCCESS || count == 0 || !providers) {
    *err = "no QnnSystem provider";
    dlclose(h);
    return false;
  }
  QNN_SYSTEM_INTERFACE_VER_TYPE sysIface = providers[0]->QNN_SYSTEM_INTERFACE_VER_NAME;

  QnnSystemContext_Handle_t ctx = nullptr;
  if (sysIface.systemContextCreate(&ctx) != QNN_SUCCESS) {
    *err = "systemContextCreate failed";
    dlclose(h);
    return false;
  }
  const QnnSystemContext_BinaryInfo_t* info = nullptr;
  Qnn_ErrorHandle_t rc = sysIface.systemContextGetMetaData(ctx, buf, size, &info);
  if (rc != QNN_SUCCESS || !info) {
    *err = "systemContextGetMetaData failed";
    sysIface.systemContextFree(ctx);
    dlclose(h);
    return false;
  }

  const QnnSystemContext_GraphInfo_t* graphs = nullptr;
  uint32_t numGraphs = 0;
  if (info->version == QNN_SYSTEM_CONTEXT_BINARY_INFO_VERSION_3) {
    graphs = info->contextBinaryInfoV3.graphs;
    numGraphs = info->contextBinaryInfoV3.numGraphs;
  } else if (info->version == QNN_SYSTEM_CONTEXT_BINARY_INFO_VERSION_2) {
    graphs = info->contextBinaryInfoV2.graphs;
    numGraphs = info->contextBinaryInfoV2.numGraphs;
  } else {
    graphs = info->contextBinaryInfoV1.graphs;
    numGraphs = info->contextBinaryInfoV1.numGraphs;
  }

  bool found = false;
  for (uint32_t i = 0; i < numGraphs && !found; ++i) {
    const QnnSystemContext_GraphInfo_t& gi = graphs[i];
    const char* name = nullptr;
    const Qnn_Tensor_t* gin = nullptr;
    const Qnn_Tensor_t* gout = nullptr;
    uint32_t nin = 0, nout = 0;
    if (gi.version == QNN_SYSTEM_CONTEXT_GRAPH_INFO_VERSION_3) {
      name = gi.graphInfoV3.graphName;
      gin = gi.graphInfoV3.graphInputs;
      nin = gi.graphInfoV3.numGraphInputs;
      gout = gi.graphInfoV3.graphOutputs;
      nout = gi.graphInfoV3.numGraphOutputs;
    } else if (gi.version == QNN_SYSTEM_CONTEXT_GRAPH_INFO_VERSION_2) {
      name = gi.graphInfoV2.graphName;
      gin = gi.graphInfoV2.graphInputs;
      nin = gi.graphInfoV2.numGraphInputs;
      gout = gi.graphInfoV2.graphOutputs;
      nout = gi.graphInfoV2.numGraphOutputs;
    } else {
      name = gi.graphInfoV1.graphName;
      gin = gi.graphInfoV1.graphInputs;
      nin = gi.graphInfoV1.numGraphInputs;
      gout = gi.graphInfoV1.graphOutputs;
      nout = gi.graphInfoV1.numGraphOutputs;
    }
    if (!name || graphName != name) continue;

    ins->clear();
    outs->clear();
    for (uint32_t k = 0; k < nin; ++k) ins->push_back(deepCopyTensor(gin[k]));
    for (uint32_t k = 0; k < nout; ++k) outs->push_back(deepCopyTensor(gout[k]));
    found = true;
    for (const auto& t : *ins) {
      const uint32_t id = t.version == QNN_TENSOR_VERSION_1 ? t.v1.id : t.v2.id;
      const uint32_t r = t.version == QNN_TENSOR_VERSION_1 ? t.v1.rank : t.v2.rank;
      const uint32_t* d = t.version == QNN_TENSOR_VERSION_1 ? t.v1.dimensions : t.v2.dimensions;
      LOGI("  in  id=%u ver=%u %s dims=%ux%ux%ux%u", id, (unsigned)t.version, tensorName(t),
           r > 0 ? d[0] : 0, r > 1 ? d[1] : 1, r > 2 ? d[2] : 1, r > 3 ? d[3] : 1);
    }
    for (const auto& t : *outs) {
      const uint32_t id = t.version == QNN_TENSOR_VERSION_1 ? t.v1.id : t.v2.id;
      const uint32_t r = t.version == QNN_TENSOR_VERSION_1 ? t.v1.rank : t.v2.rank;
      const uint32_t* d = t.version == QNN_TENSOR_VERSION_1 ? t.v1.dimensions : t.v2.dimensions;
      LOGI("  out id=%u ver=%u %s dims=%ux%ux%ux%u", id, (unsigned)t.version, tensorName(t),
           r > 0 ? d[0] : 0, r > 1 ? d[1] : 1, r > 2 ? d[2] : 1, r > 3 ? d[3] : 1);
    }
  }
  if (!found) *err = "graph not found in context: " + graphName;

  sysIface.systemContextFree(ctx);
  dlclose(h);
  return found;
}

}  // namespace

struct Graph {
  Qnn_ContextHandle_t context = nullptr;
  Qnn_GraphHandle_t graph = nullptr;
  void* mapped = nullptr;
  size_t mappedSize = 0;
  std::vector<Qnn_Tensor_t> inDesc;
  std::vector<Qnn_Tensor_t> outDesc;
  std::string name;
};

Engine::~Engine() {
  close();
  if (libHandle_) dlclose(libHandle_);
  libHandle_ = nullptr;
}

bool Engine::setError(const char* what, uint64_t code) {
  char buf[256];
  snprintf(buf, sizeof(buf), "%s failed, code=0x%llx", what, (unsigned long long)code);
  lastError_ = buf;
  LOGE("%s", buf);
  return false;
}

bool Engine::open(const std::string& libDir, const std::string& extraAdspDir) {
  // FastRPC 在 DSP 侧解析 ADSP_LIBRARY_PATH，相对路径无效——必须转绝对路径
  char resolved[PATH_MAX];
  std::string absDir = libDir;
  if (realpath(libDir.c_str(), resolved)) absDir = resolved;
  libDir_ = absDir;

  std::string path = absDir + "/libQnnHtp.so";
  libHandle_ = dlopen(path.c_str(), RTLD_NOW | RTLD_LOCAL);
  if (!libHandle_) {
    lastError_ = std::string("dlopen failed: ") + (dlerror() ? dlerror() : "?");
    return false;
  }
  auto getProviders =
      reinterpret_cast<Qnn_ErrorHandle_t (*)(const QnnInterface_t***, uint32_t*)>(
          dlsym(libHandle_, "QnnInterface_getProviders"));
  if (!getProviders) {
    lastError_ = "QnnInterface_getProviders not found";
    return false;
  }
  const QnnInterface_t** providers = nullptr;
  uint32_t count = 0;
  Qnn_ErrorHandle_t rc = getProviders(&providers, &count);
  if (rc != QNN_SUCCESS || count == 0 || !providers) {
    return setError("QnnInterface_getProviders", rc);
  }
  auto* iface = new QNN_INTERFACE_VER_TYPE(providers[0]->QNN_INTERFACE_VER_NAME);
  iface_ = iface;

  // skel 与 .cat 让 FastRPC 找到：libDir（CLI）或 nativeLibraryDir + extraAdspDir（App）。
  // 路径必须绝对且用分号分隔——DSP 侧无法解析相对路径。
  std::string adsp = absDir;
  if (!extraAdspDir.empty()) adsp += ";" + extraAdspDir;
  adsp += ";/vendor/lib/rfsa/adsp/";
  setenv("ADSP_LIBRARY_PATH", adsp.c_str(), 1);

  // 诊断日志：默认 WARN，QNN_LOG_LEVEL=verbose/debug 可开到最详细
  Qnn_LogHandle_t logger = nullptr;
  if (iface->logCreate) {
    const char* lv = getenv("QNN_LOG_LEVEL");
    QnnLog_Level_t level = QNN_LOG_LEVEL_WARN;
    if (lv && strcmp(lv, "verbose") == 0) level = QNN_LOG_LEVEL_VERBOSE;
    else if (lv && strcmp(lv, "debug") == 0) level = QNN_LOG_LEVEL_DEBUG;
    else if (lv && strcmp(lv, "info") == 0) level = QNN_LOG_LEVEL_INFO;
    else if (lv && strcmp(lv, "error") == 0) level = QNN_LOG_LEVEL_ERROR;
    if (iface->logCreate(logCallback, level, &logger) != QNN_SUCCESS) logger = nullptr;
  }
  logger_ = logger;

  Qnn_BackendHandle_t backend = nullptr;
  rc = iface->backendCreate(logger, nullptr, &backend);
  if (rc != QNN_SUCCESS) return setError("backendCreate", rc);
  backend_ = backend;

  // HTP 后端默认平台探测在本机不可用（Failed to parse default platform info: 14001），
  // 因此显式下发 SoC 型号与 DSP 架构，与转换期 htp_ext.json 保持一致。
  QnnHtpDevice_CustomConfig_t socCfg{};
  socCfg.option = QNN_HTP_DEVICE_CONFIG_OPTION_SOC;
  socCfg.socModel = 87;  // QNN_SOC_MODEL_SM8850
  QnnHtpDevice_CustomConfig_t archCfg{};
  archCfg.option = QNN_HTP_DEVICE_CONFIG_OPTION_ARCH;
  archCfg.arch.deviceId = 0;
  archCfg.arch.arch = QNN_HTP_DEVICE_ARCH_V81;

  QnnDevice_Config_t devCfgSoc = QNN_DEVICE_CONFIG_INIT;
  devCfgSoc.option = QNN_DEVICE_CONFIG_OPTION_CUSTOM;
  devCfgSoc.customConfig = reinterpret_cast<QnnDevice_CustomConfig_t>(&socCfg);
  QnnDevice_Config_t devCfgArch = QNN_DEVICE_CONFIG_INIT;
  devCfgArch.option = QNN_DEVICE_CONFIG_OPTION_CUSTOM;
  devCfgArch.customConfig = reinterpret_cast<QnnDevice_CustomConfig_t>(&archCfg);
  const QnnDevice_Config_t* deviceConfigs[3] = {&devCfgSoc, &devCfgArch, nullptr};

  Qnn_DeviceHandle_t device = nullptr;
  rc = iface->deviceCreate(logger, deviceConfigs, &device);
  if (rc != QNN_SUCCESS) return setError("deviceCreate", rc);
  device_ = device;

  LOGI("backend ready: %s", providers[0]->providerName ? providers[0]->providerName : "?");
  return true;
}

Graph* Engine::load(const std::string& ctxPath, const std::string& graphName) {
  if (!iface_ || !backend_) {
    lastError_ = "engine not open";
    return nullptr;
  }
  int fd = ::open(ctxPath.c_str(), O_RDONLY);
  if (fd < 0) {
    lastError_ = "open context failed: " + ctxPath;
    return nullptr;
  }
  struct stat st {};
  if (fstat(fd, &st) != 0 || st.st_size <= 0) {
    ::close(fd);
    lastError_ = "context file empty: " + ctxPath;
    return nullptr;
  }
  size_t size = static_cast<size_t>(st.st_size);
  void* p = mmap(nullptr, size, PROT_READ, MAP_PRIVATE, fd, 0);
  ::close(fd);
  if (p == MAP_FAILED) {
    lastError_ = "mmap context failed";
    return nullptr;
  }

  auto* g = new Graph();
  g->mapped = p;
  g->mappedSize = size;
  g->name = graphName;

  std::string metaErr;
  if (!readGraphMeta(libDir_, p, size, graphName, &g->inDesc, &g->outDesc, &metaErr)) {
    lastError_ = metaErr;
    munmap(p, size);
    delete g;
    return nullptr;
  }

  auto* iface = static_cast<QNN_INTERFACE_VER_TYPE*>(iface_);
  QnnContext_Config_t persistent = QNN_CONTEXT_CONFIG_INIT;
  persistent.option = QNN_CONTEXT_CONFIG_PERSISTENT_BINARY;
  persistent.isPersistentBinary = 1;
  const QnnContext_Config_t* configs[2] = {&persistent, nullptr};

  Qnn_ContextHandle_t ctx = nullptr;
  Qnn_ErrorHandle_t rc = iface->contextCreateFromBinary(
      static_cast<Qnn_BackendHandle_t>(backend_), static_cast<Qnn_DeviceHandle_t>(device_), configs,
      p, size, &ctx, nullptr);
  if (rc != QNN_SUCCESS) {
    rc = iface->contextCreateFromBinary(static_cast<Qnn_BackendHandle_t>(backend_),
                                        static_cast<Qnn_DeviceHandle_t>(device_), nullptr, p, size,
                                        &ctx, nullptr);
    if (rc != QNN_SUCCESS) {
      munmap(p, size);
      delete g;
      setError("contextCreateFromBinary", rc);
      return nullptr;
    }
  }
  g->context = ctx;

  Qnn_GraphHandle_t graph = nullptr;
  rc = iface->graphRetrieve(ctx, graphName.c_str(), &graph);
  if (rc != QNN_SUCCESS) {
    iface->contextFree(ctx, nullptr);
    munmap(p, size);
    delete g;
    setError("graphRetrieve", rc);
    return nullptr;
  }
  g->graph = graph;
  LOGI("loaded %s (%zu MB, graph=%s, %zu in / %zu out)", ctxPath.c_str(), size >> 20,
       graphName.c_str(), g->inDesc.size(), g->outDesc.size());
  return g;
}

void Engine::unload(Graph* g) {
  if (!g) return;
  auto* iface = static_cast<QNN_INTERFACE_VER_TYPE*>(iface_);
  if (g->context && iface) iface->contextFree(g->context, nullptr);
  if (g->mapped) munmap(g->mapped, g->mappedSize);
  delete g;
}

void Engine::close() {
  auto* iface = static_cast<QNN_INTERFACE_VER_TYPE*>(iface_);
  if (iface) {
    if (device_) iface->deviceFree(static_cast<Qnn_DeviceHandle_t>(device_));
    if (backend_) iface->backendFree(static_cast<Qnn_BackendHandle_t>(backend_));
    if (logger_ && iface->logFree) iface->logFree(static_cast<Qnn_LogHandle_t>(logger_));
  }
  device_ = nullptr;
  backend_ = nullptr;
  logger_ = nullptr;
  if (iface_) {
    delete iface;
    iface_ = nullptr;
  }
}

bool Engine::runTe(Graph* g, const int32_t* ids, float* enc) {
  auto* iface = static_cast<QNN_INTERFACE_VER_TYPE*>(iface_);
  if (!iface || !g || g->inDesc.size() != 1 || g->outDesc.size() != 1) {
    lastError_ = "te graph tensor count mismatch";
    return false;
  }
  if (!tensorMatches(g->inDesc[0], QNN_DATATYPE_INT_32, kTeIds, "input_ids") ||
      !tensorMatches(g->outDesc[0], QNN_DATATYPE_FLOAT_32, kEncDim, "last_hidden_state")) {
    lastError_ = "模型文件与程序不匹配（TE shape）";
    return false;
  }
  std::vector<Qnn_Tensor_t> in;
  in.push_back(makeExecutable(g->inDesc[0], QNN_TENSOR_TYPE_APP_WRITE, const_cast<int32_t*>(ids),
                              kTeIds * 4));
  Qnn_Tensor_t out = makeExecutable(g->outDesc[0], QNN_TENSOR_TYPE_APP_READ, enc, kEncDim * 4);
  Qnn_ErrorHandle_t rc =
      iface->graphExecute(g->graph, in.data(), 1, &out, 1, nullptr, nullptr);
  if (rc != QNN_SUCCESS) return setError("graphExecute(te)", rc);
  return true;
}

bool Engine::runUnet(Graph* g, const float* enc, const float* ts, const float* sample,
                     float* out) {
  auto* iface = static_cast<QNN_INTERFACE_VER_TYPE*>(iface_);
  if (!iface || !g || g->inDesc.size() != 3 || g->outDesc.size() != 1) {
    lastError_ = "unet graph tensor count mismatch";
    return false;
  }
  if (!tensorMatches(g->inDesc[0], QNN_DATATYPE_FLOAT_32, kEncDim, "encoder_hidden_states") ||
      !tensorMatches(g->inDesc[1], QNN_DATATYPE_FLOAT_32, 1, "timestep") ||
      !tensorMatches(g->inDesc[2], QNN_DATATYPE_FLOAT_32, kLatent, "sample") ||
      !tensorMatches(g->outDesc[0], QNN_DATATYPE_FLOAT_32, kLatent, "out_sample")) {
    lastError_ = "模型文件与程序不匹配（UNet shape）";
    return false;
  }
  std::vector<Qnn_Tensor_t> in;
  in.push_back(makeExecutable(g->inDesc[0], QNN_TENSOR_TYPE_APP_WRITE, const_cast<float*>(enc),
                              kEncDim * 4));
  in.push_back(
      makeExecutable(g->inDesc[1], QNN_TENSOR_TYPE_APP_WRITE, const_cast<float*>(ts), 4));
  in.push_back(makeExecutable(g->inDesc[2], QNN_TENSOR_TYPE_APP_WRITE,
                              const_cast<float*>(sample), kLatent * 4));
  Qnn_Tensor_t outT = makeExecutable(g->outDesc[0], QNN_TENSOR_TYPE_APP_READ, out, kLatent * 4);
  Qnn_ErrorHandle_t rc =
      iface->graphExecute(g->graph, in.data(), 3, &outT, 1, nullptr, nullptr);
  if (rc != QNN_SUCCESS) return setError("graphExecute(unet)", rc);
  return true;
}

bool Engine::runVae(Graph* g, const float* latent, float* image) {
  auto* iface = static_cast<QNN_INTERFACE_VER_TYPE*>(iface_);
  if (!iface || !g || g->inDesc.size() != 1 || g->outDesc.size() != 1) {
    lastError_ = "vae graph tensor count mismatch";
    return false;
  }
  if (!tensorMatches(g->inDesc[0], QNN_DATATYPE_FLOAT_32, kLatent, "latent") ||
      !tensorMatches(g->outDesc[0], QNN_DATATYPE_FLOAT_32, kImage, "image")) {
    lastError_ = "模型文件与程序不匹配（VAE shape）";
    return false;
  }
  std::vector<Qnn_Tensor_t> in;
  in.push_back(makeExecutable(g->inDesc[0], QNN_TENSOR_TYPE_APP_WRITE,
                              const_cast<float*>(latent), kLatent * 4));
  Qnn_Tensor_t out = makeExecutable(g->outDesc[0], QNN_TENSOR_TYPE_APP_READ, image, kImage * 4);
  Qnn_ErrorHandle_t rc =
      iface->graphExecute(g->graph, in.data(), 1, &out, 1, nullptr, nullptr);
  if (rc != QNN_SUCCESS) return setError("graphExecute(vae)", rc);
  return true;
}

bool Engine::runEsr(Graph* g, const float* image, float* out) {
  auto* iface = static_cast<QNN_INTERFACE_VER_TYPE*>(iface_);
  if (!iface || !g || g->inDesc.size() != 1 || g->outDesc.size() != 1) {
    lastError_ = "esr graph tensor count mismatch";
    return false;
  }
  if (!tensorMatches(g->inDesc[0], QNN_DATATYPE_FLOAT_32, kImage, "image") ||
      !tensorMatches(g->outDesc[0], QNN_DATATYPE_FLOAT_32, kEsrOut, "out_image")) {
    lastError_ = "模型文件与程序不匹配（超分 shape）";
    return false;
  }
  std::vector<Qnn_Tensor_t> in;
  in.push_back(makeExecutable(g->inDesc[0], QNN_TENSOR_TYPE_APP_WRITE,
                              const_cast<float*>(image), kImage * 4));
  Qnn_Tensor_t outT = makeExecutable(g->outDesc[0], QNN_TENSOR_TYPE_APP_READ, out, kEsrOut * 4);
  Qnn_ErrorHandle_t rc =
      iface->graphExecute(g->graph, in.data(), 1, &outT, 1, nullptr, nullptr);
  if (rc != QNN_SUCCESS) return setError("graphExecute(esr)", rc);
  return true;
}

}  // namespace wxqnn