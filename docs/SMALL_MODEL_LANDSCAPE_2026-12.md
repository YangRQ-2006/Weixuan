# 端侧小模型能力边界：2026-12 方案盘点

调研问题：微玄本地 4B 在手机 Agent 任务上成功率不够，除了「自己造数据训练」还有哪些开源方案？
调研日期：2026-12-12。所有数字来自各自论文/榜单，口径不同，**不要直接横比**。

---

## 零、先给结论

1. **所有显著超越通用 4B 的方案，都是训练出来的专用模型**。Sico-GUI-2B 在 AndroidWorld 上 41.1%，同底座通用模型只有 12.1%——这个差距靠提示词和工程补不回来。
2. 但「不训练」仍有三条真实可走的路：
   - **换一个别人已经训好的 4B**（白嫖训练）；
   - **免训练机制**（记忆 / 技能 / 轨迹复用 / 约束解码），文献报告 +8～16 个百分点；
   - **机械式防错**（失败屏蔽、枚举约束、状态校验），2.6B 以下"机制胜过指令"。
3. 对微玄当前形态（纯文本 + 无障碍树 + HTP），**视觉 GUI 专用模型全部跑不动**（视觉塔没有 HTP kernel），只能作为天花板参照。
4. 唯一可能一次拿到 10 个点以上的动作，是 **A/B 一个纯文本工具调用 4B**。其余都是 5～10 个点的渐进收益。

---

## 一、端侧 GUI 专用模型（视觉，微玄跑不动，但要知道天花板）

| 模型 | 参数 | 底座 | 关键成绩 | 许可/开源 | 对微玄 |
|---|---|---|---|---|---|
| Sico-GUI | 0.8B / 2B | Qwen3.5 | AndroidWorld 29.0% / 41.1%（底座 12.4% / 12.1%） | MIT，权重公开 | 视觉，HTP 无 kernel |
| Ferret-UI Lite | 3B | 自研 | AndroidWorld 28.0%，OSWorld 19.8% | 论文开源方法 | 视觉，同上 |
| LiteGUI | 2B / 3B-A3B | Qwen3-VL | ScreenSpot-Pro 46.86%，超 UI-TARS-72B（38.1%） | 训练集与基准将开源 | 视觉，同上 |
| UI-TARS | 2B / 7B / 72B | Seed | ScreenSpot 84.7 / 91.6 / — | 权重公开 | 视觉 |
| GELab-Zero | 4B | — | 国内某手机评测 54.26 分，UI-TARS-7B 仅 30.19 | 部分开源 | 视觉；说明 4B 专用可超通用 7B |
| GUI-Owl-1.5 | 2B/4B/8B/32B/235B | Qwen3-VL | 20+ GUI benchmark SOTA | 权重公开 | 视觉 |

**读法**：这张表说明"4B 专用 > 通用 7B"是成立的（GELab 4B 54.26 vs UI-TARS 7B 30.19），
但它成立的前提是**视觉 + 专门训练**。微玄现在是纯文本 + 无障碍树，换不过去。

值得盯的一个：**Sico-GUI 0.8B**。0.8B 足够小，如果哪天做"截图理解"的旁路能力，
它是唯一有可能在 CPU/GPU 上勉强跑起来的视觉模型。但那是第二条流水线，不是主链路。

---

## 二、纯文本工具调用模型（可换，llama.cpp 能跑）

| 模型 | 参数 | 架构 | 工具调用成绩 | GGUF/端侧 | 风险 |
|---|---|---|---|---|---|
| Qwen3-4B-2507 | 4B | Qwen3 | BFCL 类测试 avg 87.3 | 成熟，GGUF 齐全 | 与 Spark 谁强未知，需 A/B |
| Qwen3.5-4B | 4B | Qwen3.5 | 官方支持 tool calling，Q4_K_M 2.5 GiB | 有 GGUF | **recurrent 状态可能不能回滚 KV，会毁掉前缀复用（待核实）** |
| Hammer2.1-3B | 3B | Qwen2.5 | avg 86.7（FC 专用） | GGUF 可用 | 中文手机语境需实测 |
| xLAM-2-3B-fc | 3B | Llama-3.1 | BFCL v3 强，边缘实测 tool 0.20 s | GGUF 2.0 GB | 英文训练为主，中文指令可能弱 |
| Nanbeige4.2-3B | 3B | Looped Transformer | agentic 综合强 | GGUF 不确定 | 循环层结构，HTP 适配未知 |
| Kinetic-4B | 4B | — | 82.33%，超 Claude Haiku 4.5（80.0%） | 商业为主 | 未必可下载 |

**判断**：
- 换模型是唯一"一次到位"的可能，但代价是**所有实测归零重来**（prefill/decode/工具选对率/中文）。
- Qwen3-4B-2507 是风险最低的对照：架构和量化路径都成熟，先 A/B 它，能回答"Spark 到底是不是瓶颈"。
- Qwen3.5 系列先别碰，先确认 recurrent cache 是否真的不能部分回滚——如果能，回滚问题会让
  每轮退化成全量 prefill，正好打在我们最疼的地方。

---

## 三、免训练机制（不动模型，直接可用）

| 机制 | 代表工作 | 报告收益 | 微玄落地成本 | 适配度 |
|---|---|---|---|---|
| 轨迹复用（模板图） | Reuse/Rewrite/Reject (arXiv 2610.31712) | 1.2–1.9× 加速，复用率 82–87.5% | 中：存"任务签名→动作序列"，失败回落模型 | **高**，直接减少步数 |
| 记忆 + 技能自进化 | KnowAct-GUIClaw（HITsz，开源） | +8.5%（Kimi-2.6）/ +16.2%（Qwen3.5-35B） | 高：需要技能抽象与检索 | 中，思路可裁 |
| 主动上下文管理 | MemGUI-Agent（快手+浙大，全链路开源） | 长程任务 SOTA | 中：让模型自己决定压缩什么 | **高**，对 8K 窗口有用 |
| 机械式防错 | Advanced Stack 实测总结 | 2.6B 以下"机制胜过指令" | **低**：失败 2 次禁用该工具、枚举约束、数字校验 | **最高**，今天就能做 |
| 约束解码 | llama.cpp GBNF | 结构 100% 合法 | **低**：已有 `--grammar`/`json_schema` | 高，但有坑（见下） |
| 多 agent 分解 | Minitap（开源，AndroidWorld 100%） | 多 agent +21 点、校验 +7、元认知 +9 | 极高：6 个 agent | 低，延迟不允许 |

### GBNF 的三个坑（必须先知道，否则白做）

1. `tool_choice="auto"` 时 llama.cpp **不套 grammar、也不解析 tool_calls**。
   要约束就必须用"单一强制工具"或 `response_format=json_schema`，不是 OpenAI 式 auto 循环。
2. 约束越紧，推理越差。有实测：同一模型 GSM8K 从 76.60 跌到 49.25（JSON schema 模式）。
   缓解：**schema 字段顺序先 `thought` 后 `action`**，让模型先想再决定。
3. grammar 只保证"能解析"，不保证"选得对"。枚举值选哪个仍是模型行为。

---

## 四、评测基准（决定我们该信谁的数字）

| 基准 | 规模 | 特点 | 对微玄 |
|---|---|---|---|
| AndroidWorld | 116 任务 / 20 App | 确定性判分，已被 >90% 刷饱和 | 英文、需模拟器，参考价值下降 |
| MobileWorld | 201 任务 / 20 App | 平均 27.8 步（AndroidWorld 14.3），62.2% 跨 App，最好 51.7% | 更接近真实手机任务 |
| MemGUI-Bench | 长程 | 平均步数最长 | 长任务参考 |
| 自建 tasks_mobile.json | 10 条 | 中文、真实包名、带步数预算 | **当前最该用的** |

注意：AndroidWorld 的 90%+ 和 MobileWorld 的 51.7% 不是同一难度。看到"某模型 AndroidWorld 40%"
不要直接换算成"我们的任务也能到 40%"。

---

## 五、给微玄的排序（按投入产出）

**第一梯队（本周，零训练、零换模型）**
1. 失败 2 次自动禁用该工具（防死循环）——改执行器 20 行。
2. GBNF/JSON Schema 约束工具调用，schema 先 `thought` 后 `action`。
3. 轨迹复用 MVP：同包名 + 同任务签名命中上次成功序列，直接回放，失败回落。

**第二梯队（2–4 周，换模型 A/B）**
4. 用现成 GGUF 在 HTP 上跑 Qwen3-4B-2507，与 Spark 同轮对照：
   工具选对率、任务步数、prefill/decode。**这是唯一可能一次 10+ 点的动作。**
5. 若 Qwen3-4B 不显著更好，则说明瓶颈不在底座，回到机制层。

**第三梯队（观察，不做）**
6. 视觉 GUI 模型（Sico-GUI / LiteGUI / GUI-Owl）——HTP 无视觉 kernel。
7. 自建数据 SFT——用户已排除，且 4B SFT 需要 GPU + 数万条轨迹。
8. 多 agent——每步多次调用，端侧延迟不允许。

---

## 六、待核实清单

- [ ] Qwen3.5 系列是否真的不能回滚 KV（recurrent state）。若是，直接排除。
- [ ] Hammer2.1-3B / xLAM-2-3B 的中文手机指令表现（现有分数都是英文 BFCL）。
- [ ] Sico-GUI-0.8B 的视觉塔能否在 CPU 上以可接受延迟跑（作为旁路，不是主链路）。
- [ ] Reuse/Rewrite/Reject 的模板图在中文 App 上的命中率（论文是英文 AndroidWorld）。

---

## 来源

- Sico-GUI：https://tpsreport.news/news/microsoft-sico-gui-0-8b-android-agent
- Ferret-UI Lite：https://arxiv.org/html/2509.26539v1
- LiteGUI：https://developer.mthreads.com/news/26
- UI-TARS：https://seed-tars.com/1/
- GUI-Owl / MobileAgent：https://github.com/X-PLUG/MobileAgent
- MobileWorld：https://aclanthology.org/2026.acl-long.278.pdf
- KnowAct-GUIClaw：https://arxiv.org/html/2607.12625，代码 https://github.com/HITsz-TMG/KnowAct
- MemGUI-Agent：https://memgui-agent.github.io/，代码 https://github.com/kwai/MemGUI-Agent
- SE-GA：https://arxiv.org/html/2605.16883v1
- 轨迹复用：https://arxiv.org/html/2610.31712
- Minitap：https://arxiv.org/html/2602.07787v1
- 边缘工具调用实测：https://edgevox.nrl.ai/documentation/reports/slm-tool-calling-benchmark
- 小模型工具调用对比：https://posttrainllm.com/docs/learn/tool-calling-frontier-parity/
- Kinetic-4B：https://consciousengines.com/research/kinetic-4b-a-4-billion-parameter-model-that-outperforms-claude-haiku-at-tool-calling
- GBNF 约束工具调用：https://atomicagent.io/blog/gbnf-grammar-constrained-tool-calling/
- GBNF 的代价与坑：https://advanced-stack.com/fields-notes/tool-calling-small-local-models-thought-field.html
- Qwen3.5-4B 端侧：https://studiotvai.com/vram-requirements/qwen3-5-4b
