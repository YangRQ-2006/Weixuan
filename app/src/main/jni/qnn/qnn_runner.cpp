// JNI 薄封装：把 qnn_core 的三个图暴露给 Kotlin。
//
// 加载约定：一个 handle 同时持有 TE / UNet / VAE 三个 context，
// 文件名固定（unet.bin / text_encoder.bin / vae.bin），由 Kotlin 侧保证目录正确。
#include <jni.h>
#include <unistd.h>

#include <cstdlib>
#include <new>

#include "qnn_core.h"

namespace {

struct Handle {
  wxqnn::Engine engine;
  wxqnn::Graph* te = nullptr;
  wxqnn::Graph* unet = nullptr;
  wxqnn::Graph* vae = nullptr;
  /** 超分图（可选）：esrgan.bin 存在且加载成功才非空，缺了不影响出图。 */
  wxqnn::Graph* esr = nullptr;
};

thread_local jstring g_lastError = nullptr;  // 由 nativeLastError 分配，调用方取走

std::string g_lastErrorStr;

}  // namespace

extern "C" {

JNIEXPORT jstring JNICALL
Java_cn_yangrq_weixuan_local_QnnRunner_nativeLastError(JNIEnv* env, jobject) {
  return env->NewStringUTF(g_lastErrorStr.c_str());
}

/**
 * 加载三个 context。libDir 为 libQnnHtp.so 所在目录（App 里是 nativeLibraryDir），
 * adspDir 为额外 ADSP 搜索目录（App 里放 .cat 的文件目录）；modelDir 内含
 * unet.bin、text_encoder.bin、vae.bin。成功返回非 0 handle；失败返回 0，原因见 nativeLastError。
 */
JNIEXPORT jlong JNICALL
Java_cn_yangrq_weixuan_local_QnnRunner_nativeCreate(JNIEnv* env, jobject, jstring libDir,
                                                    jstring adspDir, jstring modelDir) {
  const char* libS = env->GetStringUTFChars(libDir, nullptr);
  const char* adspS = adspDir ? env->GetStringUTFChars(adspDir, nullptr) : nullptr;
  const char* dirS = env->GetStringUTFChars(modelDir, nullptr);
  std::string lib(libS), dir(dirS), extra(adspS ? adspS : "");
  env->ReleaseStringUTFChars(libDir, libS);
  if (adspS) env->ReleaseStringUTFChars(adspDir, adspS);
  env->ReleaseStringUTFChars(modelDir, dirS);

  auto* h = new (std::nothrow) Handle();
  if (!h) {
    g_lastErrorStr = "out of memory";
    return 0;
  }
  if (!h->engine.open(lib, extra)) {
    g_lastErrorStr = h->engine.lastError();
    delete h;
    return 0;
  }
  h->te = h->engine.load(dir + "/text_encoder.bin", wxqnn::kGraphTe);
  h->unet = h->engine.load(dir + "/unet.bin", wxqnn::kGraphUnet);
  h->vae = h->engine.load(dir + "/vae.bin", wxqnn::kGraphVae);
  if (!h->te || !h->unet || !h->vae) {
    g_lastErrorStr = h->engine.lastError();
    h->engine.unload(h->te);
    h->engine.unload(h->unet);
    h->engine.unload(h->vae);
    h->engine.close();
    delete h;
    return 0;
  }
  // 超分是**可选**能力：文件不在或加载失败都不该拖垮基础出图。
  // 加载失败时先把错误留在 g_lastErrorStr（Kotlin 侧按需读），随后清空以免冒充 create 失败。
  if (access((dir + "/esrgan.bin").c_str(), R_OK) == 0) {
    h->esr = h->engine.load(dir + "/esrgan.bin", wxqnn::kGraphEsr);
    if (!h->esr) {
      g_lastErrorStr = "超分图加载失败（已跳过，仍可 512 出图）：" + h->engine.lastError();
      return reinterpret_cast<jlong>(h);
    }
  }
  return reinterpret_cast<jlong>(h);
}

/** 当前 handle 是否带超分图。 */
JNIEXPORT jboolean JNICALL
Java_cn_yangrq_weixuan_local_QnnRunner_nativeHasEsr(JNIEnv*, jobject, jlong handle) {
  auto* h = reinterpret_cast<Handle*>(handle);
  return (h && h->esr) ? JNI_TRUE : JNI_FALSE;
}

/**
 * 超分：in（3×512×512，[0,1] 的 RGB 平面）→ out（2048×2048 的 ARGB 像素）。
 * 在 native 侧直接转像素，避免把 50MB 的 float 数组搬进 JVM。
 */
JNIEXPORT jboolean JNICALL
Java_cn_yangrq_weixuan_local_QnnRunner_nativeRunEsr(JNIEnv* env, jobject, jlong handle,
                                                    jfloatArray in, jintArray out) {
  auto* h = reinterpret_cast<Handle*>(handle);
  const int side = 2048;
  if (!h || !h->esr || env->GetArrayLength(in) < wxqnn::kImage ||
      env->GetArrayLength(out) < side * side) {
    g_lastErrorStr = h && !h->esr ? "超分模型未加载" : "bad array size";
    return JNI_FALSE;
  }
  jfloat* inP = env->GetFloatArrayElements(in, nullptr);
  auto* buf = static_cast<float*>(malloc(sizeof(float) * wxqnn::kEsrOut));
  if (!buf) {
    env->ReleaseFloatArrayElements(in, inP, JNI_ABORT);
    g_lastErrorStr = "out of memory (esr)";
    return JNI_FALSE;
  }
  bool ok = h->engine.runEsr(h->esr, inP, buf);
  if (!ok) g_lastErrorStr = h->engine.lastError();
  env->ReleaseFloatArrayElements(in, inP, JNI_ABORT);
  if (!ok) {
    free(buf);
    return JNI_FALSE;
  }
  auto* px = static_cast<jint*>(env->GetPrimitiveArrayCritical(out, nullptr));
  if (!px) {
    free(buf);
    g_lastErrorStr = "GetPrimitiveArrayCritical failed";
    return JNI_FALSE;
  }
  const int plane = side * side;
  for (int i = 0; i < plane; ++i) {
    // [0,1] → 0..255（四舍五入），与 Kotlin 侧 VAE 输出同一套映射
    int r = static_cast<int>(buf[i] * 255.0f + 0.5f);
    int g2 = static_cast<int>(buf[plane + i] * 255.0f + 0.5f);
    int b = static_cast<int>(buf[2 * plane + i] * 255.0f + 0.5f);
    if (r < 0) r = 0; else if (r > 255) r = 255;
    if (g2 < 0) g2 = 0; else if (g2 > 255) g2 = 255;
    if (b < 0) b = 0; else if (b > 255) b = 255;
    px[i] = static_cast<jint>(0xFF000000u | (r << 16) | (g2 << 8) | b);
  }
  env->ReleasePrimitiveArrayCritical(out, px, 0);
  free(buf);
  return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_cn_yangrq_weixuan_local_QnnRunner_nativeDestroy(JNIEnv*, jobject, jlong handle) {
  auto* h = reinterpret_cast<Handle*>(handle);
  if (!h) return;
  h->engine.unload(h->te);
  h->engine.unload(h->unet);
  h->engine.unload(h->vae);
  h->engine.unload(h->esr);
  h->engine.close();
  delete h;
}

JNIEXPORT jboolean JNICALL
Java_cn_yangrq_weixuan_local_QnnRunner_nativeRunTe(JNIEnv* env, jobject, jlong handle,
                                                   jintArray ids, jfloatArray out) {
  auto* h = reinterpret_cast<Handle*>(handle);
  if (!h || env->GetArrayLength(ids) < wxqnn::kTeIds ||
      env->GetArrayLength(out) < wxqnn::kEncDim) {
    g_lastErrorStr = "bad array size";
    return JNI_FALSE;
  }
  jint* idsP = env->GetIntArrayElements(ids, nullptr);
  jfloat* outP = env->GetFloatArrayElements(out, nullptr);
  bool ok = h->engine.runTe(h->te, idsP, outP);
  if (!ok) g_lastErrorStr = h->engine.lastError();
  env->ReleaseIntArrayElements(ids, idsP, JNI_ABORT);
  env->ReleaseFloatArrayElements(out, outP, 0);
  return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_cn_yangrq_weixuan_local_QnnRunner_nativeRunUnet(JNIEnv* env, jobject, jlong handle,
                                                     jfloatArray enc, jfloatArray ts,
                                                     jfloatArray sample, jfloatArray out) {
  auto* h = reinterpret_cast<Handle*>(handle);
  if (!h || env->GetArrayLength(enc) < wxqnn::kEncDim ||
      env->GetArrayLength(sample) < wxqnn::kLatent || env->GetArrayLength(out) < wxqnn::kLatent) {
    g_lastErrorStr = "bad array size";
    return JNI_FALSE;
  }
  jfloat* encP = env->GetFloatArrayElements(enc, nullptr);
  jfloat* tsP = env->GetFloatArrayElements(ts, nullptr);
  jfloat* sampleP = env->GetFloatArrayElements(sample, nullptr);
  jfloat* outP = env->GetFloatArrayElements(out, nullptr);
  bool ok = h->engine.runUnet(h->unet, encP, tsP, sampleP, outP);
  if (!ok) g_lastErrorStr = h->engine.lastError();
  env->ReleaseFloatArrayElements(enc, encP, JNI_ABORT);
  env->ReleaseFloatArrayElements(ts, tsP, JNI_ABORT);
  env->ReleaseFloatArrayElements(sample, sampleP, JNI_ABORT);
  env->ReleaseFloatArrayElements(out, outP, 0);
  return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_cn_yangrq_weixuan_local_QnnRunner_nativeRunVae(JNIEnv* env, jobject, jlong handle,
                                                    jfloatArray latent, jfloatArray out) {
  auto* h = reinterpret_cast<Handle*>(handle);
  if (!h || env->GetArrayLength(latent) < wxqnn::kLatent ||
      env->GetArrayLength(out) < wxqnn::kImage) {
    g_lastErrorStr = "bad array size";
    return JNI_FALSE;
  }
  jfloat* latP = env->GetFloatArrayElements(latent, nullptr);
  jfloat* outP = env->GetFloatArrayElements(out, nullptr);
  bool ok = h->engine.runVae(h->vae, latP, outP);
  if (!ok) g_lastErrorStr = h->engine.lastError();
  env->ReleaseFloatArrayElements(latent, latP, JNI_ABORT);
  env->ReleaseFloatArrayElements(out, outP, 0);
  return ok ? JNI_TRUE : JNI_FALSE;
}

}  // extern "C"
