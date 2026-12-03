// 真机测试 CLI：常驻进程，一次性加载三个 context，之后按行接收命令。
//
// 用它的原因：qnn-net-run 每次调用都要重新反序列化 1.7GB context（约 5.5s），
// 出图 20 步要跑 40 次 UNet，光加载就 4 分钟。常驻进程把加载成本摊成一次。
//
// 用法：qnn_cli <libDir> <modelDir>
// 协议（stdin 一行一条，stdout 回 OK / ERR <原因>）：
//   te   <ids.raw int32[77]>            <enc_out.raw>
//   unet <enc.raw> <ts.raw> <x.raw>      <out.raw>
//   vae  <latent.raw>                    <img_out.raw>
//   esr  <img.raw [3*512*512]>           <out.raw [3*2048*2048]>   （可选，需 esrgan.bin）
//   quit
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>

#include "qnn_core.h"

namespace {

std::vector<float> readFloats(const char* path, size_t expect) {
  std::vector<float> v(expect, 0.f);
  FILE* f = fopen(path, "rb");
  if (!f) return {};
  size_t n = fread(v.data(), sizeof(float), expect, f);
  fclose(f);
  if (n != expect) return {};
  return v;
}

bool writeFloats(const char* path, const float* data, size_t count) {
  FILE* f = fopen(path, "wb");
  if (!f) return false;
  size_t n = fwrite(data, sizeof(float), count, f);
  fclose(f);
  return n == count;
}

}  // namespace

int main(int argc, char** argv) {
  if (argc < 3) {
    fprintf(stderr, "usage: %s <libDir> <modelDir> [adspDir]\n", argv[0]);
    return 2;
  }
  const std::string libDir = argv[1];
  const std::string modelDir = argv[2];
  const std::string adspDir = argc > 3 ? argv[3] : "";

  wxqnn::Engine engine;
  if (!engine.open(libDir, adspDir)) {
    printf("ERR open %s\n", engine.lastError().c_str());
    fflush(stdout);
    return 1;
  }
  wxqnn::Graph* te = engine.load(modelDir + "/text_encoder.bin", wxqnn::kGraphTe);
  if (!te) {
    printf("ERR te %s\n", engine.lastError().c_str());
    fflush(stdout);
    return 1;
  }
  wxqnn::Graph* unet = engine.load(modelDir + "/unet.bin", wxqnn::kGraphUnet);
  if (!unet) {
    printf("ERR unet %s\n", engine.lastError().c_str());
    fflush(stdout);
    return 1;
  }
  wxqnn::Graph* vae = engine.load(modelDir + "/vae.bin", wxqnn::kGraphVae);
  if (!vae) {
    printf("ERR vae %s\n", engine.lastError().c_str());
    fflush(stdout);
    return 1;
  }
  printf("READY\n");
  fflush(stdout);

  // 超分图是可选件：没有 esrgan.bin 就不加载，esr 命令会回 ERR
  wxqnn::Graph* esr = nullptr;
  {
    FILE* probe = fopen((modelDir + "/esrgan.bin").c_str(), "rb");
    if (probe) {
      fclose(probe);
      esr = engine.load(modelDir + "/esrgan.bin", wxqnn::kGraphEsr);
      if (!esr) printf("WARN esr %s\n", engine.lastError().c_str());
      else printf("READY esr\n");
      fflush(stdout);
    }
  }

  char line[1024];
  std::vector<float> enc(wxqnn::kEncDim);
  std::vector<float> ts(1);
  std::vector<float> x(wxqnn::kLatent);
  std::vector<float> outLat(wxqnn::kLatent);
  std::vector<float> img(wxqnn::kImage);

  while (fgets(line, sizeof(line), stdin)) {
    char cmd[16] = {0};
    char a[512] = {0}, b[512] = {0}, c[512] = {0}, d[512] = {0};
    int n = sscanf(line, "%15s %511s %511s %511s %511s", cmd, a, b, c, d);
    if (n < 1) continue;
    if (strcmp(cmd, "quit") == 0) break;

    if (strcmp(cmd, "te") == 0 && n >= 3) {
      std::vector<int32_t> ids(wxqnn::kTeIds);
      FILE* f = fopen(a, "rb");
      if (!f || fread(ids.data(), 4, wxqnn::kTeIds, f) != wxqnn::kTeIds) {
        if (f) fclose(f);
        printf("ERR read ids\n");
        fflush(stdout);
        continue;
      }
      fclose(f);
      if (!engine.runTe(te, ids.data(), enc.data())) {
        printf("ERR %s\n", engine.lastError().c_str());
      } else if (!writeFloats(b, enc.data(), wxqnn::kEncDim)) {
        printf("ERR write enc\n");
      } else {
        printf("OK\n");
      }
      fflush(stdout);
    } else if (strcmp(cmd, "unet") == 0 && n >= 5) {
      auto e = readFloats(a, wxqnn::kEncDim);
      auto t = readFloats(b, 1);
      auto s = readFloats(c, wxqnn::kLatent);
      if (e.empty() || t.empty() || s.empty()) {
        printf("ERR read tensors\n");
        fflush(stdout);
        continue;
      }
      if (!engine.runUnet(unet, e.data(), t.data(), s.data(), outLat.data())) {
        printf("ERR %s\n", engine.lastError().c_str());
      } else if (!writeFloats(d, outLat.data(), wxqnn::kLatent)) {
        printf("ERR write unet out\n");
      } else {
        printf("OK\n");
      }
      fflush(stdout);
    } else if (strcmp(cmd, "vae") == 0 && n >= 3) {
      auto lat = readFloats(a, wxqnn::kLatent);
      if (lat.empty()) {
        printf("ERR read latent\n");
        fflush(stdout);
        continue;
      }
      if (!engine.runVae(vae, lat.data(), img.data())) {
        printf("ERR %s\n", engine.lastError().c_str());
      } else if (!writeFloats(b, img.data(), wxqnn::kImage)) {
        printf("ERR write image\n");
      } else {
        printf("OK\n");
      }
      fflush(stdout);
    } else if (strcmp(cmd, "esr") == 0 && n >= 3) {
      if (!esr) {
        printf("ERR no esr graph\n");
        fflush(stdout);
        continue;
      }
      auto src = readFloats(a, wxqnn::kImage);
      if (src.empty()) {
        printf("ERR read image\n");
        fflush(stdout);
        continue;
      }
      std::vector<float> out(wxqnn::kEsrOut);
      if (!engine.runEsr(esr, src.data(), out.data())) {
        printf("ERR %s\n", engine.lastError().c_str());
      } else if (!writeFloats(b, out.data(), wxqnn::kEsrOut)) {
        printf("ERR write esr out\n");
      } else {
        printf("OK\n");
      }
      fflush(stdout);
    } else {
      printf("ERR unknown cmd\n");
      fflush(stdout);
    }
  }

  engine.unload(esr);
  engine.unload(vae);
  engine.unload(unet);
  engine.unload(te);
  engine.close();
  return 0;
}
