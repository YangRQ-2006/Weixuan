# 从 MobileAgent 迁移了什么（2026-12-12）

上游：`https://github.com/X-PLUG/MobileAgent`（通义实验室，9.4k star，v1→v3.5 共八个子项目）。

## 一、先划边界：它和微玄是相反的取舍

| 维度 | MobileAgent | 微玄 |
|---|---|---|
| 模型 | 云端 GUI-Owl（2B–235B，基于 Qwen3-VL） | 端侧 4B 纯文本（Spark-X2.5） |
| 输入 | 全屏截图 + 视觉塔 | 无障碍节点树（截图按需） |
| 架构 | 多代理：规划 / 决策 / 反思 / 记忆 | 单模型单循环 |
| 每步成本 | 一次云端 VLM 调用，无所谓 | 一次 2.5–3K token 的 prefill，≈3.4 s |

所以**多代理框架不能搬**：它每步要 3–5 次 VLM 调用，搬到本地就是每步 15–18 秒。
能搬的是它验证过的**方法论**，而不是它的运行时。

## 二、拿来的三条

### 1. 任务级评测口径（主项）

`scripts/bench/task_eval.py` + `scripts/bench/tasks_mobile.json`

- 原来只有 `agent_eval.py`：单句 → 该调哪个工具，判 format / name / args。它回答"工具选得对不对"。
- 现在补上：一个任务要**几步、累计多少 prompt token、有没有原样重放**。它回答"这个任务贵不贵"。
- 关键指标不是轮数而是 **Σ prompt_tokens**：每轮都要重新 prefill 一遍历史，12 轮任务的真实成本是 12 次 prefill。
- 支持 `--env fail_once`：第一次动作回 `screen_changed=false`，用来测"反思分支到底有没有被触发"。
- `--selftest` 不联网即可验证统计逻辑（已通过）。

对应上游：AndroidWorld 的 `task success + steps` 口径，以及 v2 的 reflection 触发条件。

### 2. 动作空间的唯一判据

`AgentPromptBuilder.buildLocalAgentMessages()` 规则 3

原来写的是"点击/长按/滑动优先用 tap_element/long_press_element/swipe"——`swipe` 其实不吃
`observation_id`，这句话本身有歧义。现在改成互斥判定：

```
可识别节点 → tap_element
只有文字/大块区域、拿不到节点 → tap_area
画布/地图/图片内的纯位置 → tap
```

对应上游：GUI-Owl 的动作空间只有 click / long_press / swipe / type / back / home / wait / open_app，
每个动作只有一个适用条件，不存在两个工具抢同一个意图。**不是砍工具**，13 个核心工具一个没少。

### 3. 失败后的原因分支

`AgentPromptBuilder.buildLocalAgentMessages()` 规则 5

原来是"先重新观察再换方式"——对 4B 来说"换方式"是一句空话。现在拆成可执行分支：

```
界面完全没变 → 目标不在当前屏，先滚动或返回
出现弹窗/蒙层 → 先关掉
输入没写进去 → 先点输入框再输入
节点过期 → 重新观察
```

对应上游：Mobile-Agent-v2 的 Reflection Agent。区别是我们不额外调一次模型，
而是把反思结论直接写进提示词的分支表——**零推理开销**，这是端侧唯一可行的形态。

## 三、明确不拿的三条

| 不拿 | 原因 |
|---|---|
| 多代理（规划/决策/反思分离） | 每步 3–5 次模型调用，本地 5 s/步 → 15–18 s/步 |
| 全屏截图输入 | 1220×2656 约 2900–4000 visual token，prefill 已占端到端 67% |
| GUI-Critic-R1（操作前诊断） | 多一次前向 = +2–3 s/步，超出延迟预算 |

## 四、留给未来的一个信号

GUI-Owl-1.5 有 **4B** 版本，基于 Qwen3-VL，GUI 专项（grounding、坐标输出天然对齐）。
如果哪天重启视觉方案，它应该是第一候选，而不是随便找个通用 VLM。

但 Qwen3-VL 带视觉塔和动态分辨率，HTP 上大概率没有对应 kernel（mRoPE + 视觉编码器），
只能 CPU/GPU 跑——那时速度就不是现在这个量级了。所以它是"候选"，不是"路线"。

## 五、怎么验证这次改动

```bash
# 1) 统计逻辑（不需要设备，已通过）
python3 scripts/bench/task_eval.py --selftest

# 2) 真机基线（设备在手时）
adb forward tcp:18787 tcp:18787
python3 scripts/bench/task_eval.py --base-url http://127.0.0.1:18787 --repeat 3 \
        --json-out /tmp/task_baseline.json

# 3) 反思分支是否生效
python3 scripts/bench/task_eval.py --env fail_once --tasks tasks_mobile.json

# 4) 核心集 vs 全量工具，看「累计 prompt token」差多少
python3 scripts/bench/task_eval.py --tools core
```

判定标准（先立后破）：

- 任务平均步数 ≤ 6，最大 ≤ 10；
- 重复动作总数 = 0（有重复说明规则 5 没进模型）；
- 累计 prompt token 中位 ≤ 12000（约 4 轮 × 3K）。

这三个数拿到之后，任何"减少步数"的改动才有裁决标准。
