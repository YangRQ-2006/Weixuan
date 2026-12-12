#!/usr/bin/env python3
"""微玄 任务级评测台（口径移植自 MobileAgent / AndroidWorld）。

和 agent_eval.py 的区别：
- agent_eval.py 测的是「一句话该调哪个工具」——单步、无状态、判 format/name/args。
- 本脚本测的是「一个任务要走几步、累计多少 prefill」——多轮、有状态、判收敛与浪费。

为什么端侧必须看「累计 prompt token」而不是「轮数」：
微玄每轮都要把 system + 历史 + 工具 schema 重新 prefill 一遍（服务端前缀缓存只在
同一会话内有效），所以一次任务真实成本 ≈ Σ(每轮 prompt_tokens)。
12 轮任务 = 12 次 prefill，这才是 6–8 秒 TTFT 的来源。轮数只是它的影子。

用法（开发机，无真机也可跑）：
    # 1) 只验证统计逻辑，不联网
    python3 task_eval.py --selftest

    # 2) 打真机或本机 llama-server（口径与 App 一致）
    adb forward tcp:18787 tcp:18787
    python3 task_eval.py --base-url http://127.0.0.1:18787 --tasks tasks_mobile.json --repeat 3

    # 3) 换工具集 / 改预算 / 用失败注入测反思
    python3 task_eval.py --tools core --max-budget 8 --env fail_once

设计约束（刻意保持）：
- 只依赖标准库，能在任何有 Python3 的机器上跑；
- 工具结果是 stub，不代表真实 UI。它测的是「规划与收敛」，不测「界面识别」；
- 真正上机时用 --stub 传入录制好的工具结果，可把同一任务变成确定性回放。
"""
import argparse
import json
import pathlib
import statistics
import sys
import time
import urllib.request

HERE = pathlib.Path(__file__).resolve().parent

SYSTEM_PROMPT = (
    "你是微玄（WeiXuan），运行在 Android 手机内，可以用工具读取和操作这台手机。"
    "工具已经开放；用户要求操作手机时直接调用工具。"
    "一次只调用一个最合适的工具；成功的动作结果里带 after，能继续就直接用其中的 observation_id。"
    "当前工具列表里没有能完成目标的工具时，先用 find_tools 检索，不要臆造工具名。"
    "任务完成后用一两句话说明真实结果；失败或未确认要直说。"
)

# 端侧实测速率：3074 token prompt / 3453 ms prefill ≈ 890 t/s；decode 14 t/s。
# 只用于把 token 换算成「如果跑在手机上要多久」，不代表当前 server 的真实耗时。
DEFAULT_PP_TPS = 900.0
DEFAULT_TG_TPS = 14.0


def http_transport(base_url, timeout):
    def send(payload):
        req = urllib.request.Request(
            base_url.rstrip("/") + "/v1/chat/completions",
            data=json.dumps(payload, ensure_ascii=False).encode("utf-8"),
            headers={"Content-Type": "application/json"},
            method="POST",
        )
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return json.loads(r.read().decode("utf-8"))
    return send


def extract_calls(msg):
    """返回 [(name, args_dict)]，兼容 tool_calls 与旧的 function_call。"""
    out = []
    for tc in msg.get("tool_calls") or []:
        fn = tc.get("function") or {}
        raw = fn.get("arguments") or "{}"
        try:
            args = json.loads(raw) if isinstance(raw, str) else (raw or {})
        except Exception:
            args = {"__unparsed__": raw}
        out.append((fn.get("name") or "", args))
    if not out:
        fc = msg.get("function_call")
        if fc:
            try:
                args = json.loads(fc.get("arguments") or "{}")
            except Exception:
                args = {"__unparsed__": fc.get("arguments")}
            out.append((fc.get("name") or "", args))
    return out


def canon(args):
    """参数规范化，用于判定「是否原样重复」。坐标抖动 ±2px 视为同一次动作。"""
    def scrub(v):
        if isinstance(v, bool):
            return v
        if isinstance(v, (int, float)):
            return int(round(v / 2.0)) * 2
        if isinstance(v, str):
            return v.strip()
        if isinstance(v, dict):
            return {k: scrub(x) for k, x in sorted(v.items())}
        if isinstance(v, list):
            return [scrub(x) for x in v]
        return v
    return json.dumps(scrub(args), ensure_ascii=False, sort_keys=True, separators=(",", ":"))


class StubEnv:
    """最小的假设备环境：只保证「动作有回执」，不模拟真实 UI。"""

    def __init__(self, package="com.tencent.mm"):
        self.n = 0
        self.package = package
        self.failed_once = False

    def _obs(self, changed=True, nodes=None):
        self.n += 1
        oid = f"obs-{self.n}"
        return {
            "ok": True,
            "observation_id": oid,
            "package": self.package,
            "screen_changed": changed,
            "node_count": len(nodes or []),
            "actionable": ["0:搜索", "1:发送"],
            "ui_nodes": nodes or [
                {"index": 0, "text": "搜索", "class": "EditText",
                 "center": {"x": 540, "y": 300}, "clickable": True},
                {"index": 1, "text": "发送", "class": "Button",
                 "center": {"x": 1020, "y": 2320}, "clickable": True},
            ],
            "note": "screen_changed=true。ui_nodes 只列变化节点；未列出的沿用上一屏 index。",
        }

    def result(self, name, args, env_mode):
        self.n += 1
        if name == "observe_screen":
            if env_mode == "no_node":
                return {"ok": True, "observation_id": f"obs-{self.n}", "package": self.package,
                        "node_count": 0, "ui_nodes": [],
                        "note": "节点树为空（页面为自绘/画布）。需要截图时传 include_screenshot=true。"}
            return self._obs()
        if name in ("tap", "tap_element", "tap_area", "long_press", "long_press_element"):
            if env_mode == "fail_once" and not self.failed_once:
                self.failed_once = True
                return {"ok": True, "observation_id": f"obs-{self.n}", "screen_changed": False,
                        "note": "界面没有可见变化，动作可能未生效；沿用上一屏的 index 换目标或方式，不要原样重复。"}
            return self._obs()
        if name in ("scroll", "scroll_element", "swipe"):
            return self._obs()
        if name in ("type_text", "input_text", "paste_text"):
            return {"ok": True, "observation_id": f"obs-{self.n}", "submitted": False,
                    "note": "文本已写入，未提交；需要发送时点发送按钮。"}
        if name == "launch_app":
            self.package = str((args or {}).get("package") or self.package)
            return {"ok": True, "package": self.package, "observation_id": f"obs-{self.n}"}
        if name == "find_tools":
            return {"ok": True, "query": (args or {}).get("query", ""), "matched_count": 1,
                    "matched": [{"tool": "set_device_state", "desc": "开关 WiFi/蓝牙/飞行模式"}],
                    "note": "这些工具的完整定义已在下一轮工具列表中。"}
        if name in ("terminal", "run_command"):
            return {"ok": True, "stdout": "ok\n", "exit_code": 0}
        return {"ok": True, "observation_id": f"obs-{self.n}"}


def run_task(task, send, tools, send_tools, env_mode, max_steps, pp_tps, tg_tps):
    messages = [{"role": "system", "content": SYSTEM_PROMPT},
                {"role": "user", "content": task["say"]}]
    stub = StubEnv(task.get("package") or StubEnv().package)
    calls, prompt_total, pred_total, dups = [], 0, 0, 0
    seen, wall_ms, done_reason = {}, 0.0, "budget"

    for step in range(max_steps):
        payload = {
            "messages": messages,
            "tools": send_tools(tools),
            "tool_choice": "auto",
            "temperature": 0,
            "max_tokens": 160,
            "cache_prompt": False,
        }
        t0 = time.time()
        try:
            resp = send(payload)
        except Exception as e:  # 网络/服务端异常都算这一步失败，不中断整轮
            done_reason = f"error:{type(e).__name__}"
            wall_ms += (time.time() - t0) * 1000
            break
        wall_ms += (time.time() - t0) * 1000

        usage = resp.get("usage") or {}
        prompt_total += int(usage.get("prompt_tokens") or 0)
        pred_total += int(usage.get("completion_tokens") or 0)
        msg = ((resp.get("choices") or [{}])[0].get("message")) or {}
        batch = extract_calls(msg)

        if not batch:
            done_reason = "answer"
            messages.append({"role": "assistant", "content": msg.get("content") or ""})
            break

        assistant = {"role": "assistant", "content": msg.get("content") or "",
                     "tool_calls": [{"id": f"c{step}_{i}", "type": "function",
                                     "function": {"name": n, "arguments": json.dumps(a, ensure_ascii=False)}}
                                    for i, (n, a) in enumerate(batch)]}
        messages.append(assistant)

        for i, (name, args) in enumerate(batch):
            key = (name, canon(args))
            if key in seen:
                dups += 1
            seen[key] = True
            calls.append({"name": name, "args": args})
            messages.append({"role": "tool", "tool_call_id": f"c{step}_{i}",
                             "content": json.dumps(stub.result(name, args, env_mode), ensure_ascii=False)})

    names = [c["name"] for c in calls]
    expect = task.get("expect_tools") or []
    hit = [t for t in expect if t in names]
    est_s = prompt_total / pp_tps + pred_total / tg_tps
    return {
        "id": task["id"],
        "steps": len(calls),
        "wall_ms": round(wall_ms),
        "prompt_tokens": prompt_total,
        "pred_tokens": pred_total,
        "dup_actions": dups,
        "expect_hit": f"{len(hit)}/{len(expect)}" if expect else "-",
        "budget_ok": len(calls) <= int(task.get("budget") or max_steps),
        "done": done_reason,
        "est_device_s": round(est_s, 2),
        "tool_sequence": " > ".join(names),
    }


def summarize(rows):
    if not rows:
        return {}
    def med(k):
        return statistics.median([r[k] for r in rows])
    return {
        "tasks": len(rows),
        "answers": sum(1 for r in rows if r["done"] == "answer"),
        "budget_ok": sum(1 for r in rows if r["budget_ok"]),
        "steps_med": med("steps"),
        "steps_max": max(r["steps"] for r in rows),
        "prompt_tokens_med": med("prompt_tokens"),
        "dup_total": sum(r["dup_actions"] for r in rows),
        "est_device_s_med": med("est_device_s"),
    }


def load_tools(kind):
    full = json.loads((HERE / "agent_tools_full.json").read_text(encoding="utf-8"))
    if kind == "full":
        return full
    if kind != "core":
        raise SystemExit(f"未知 --tools: {kind}")
    core = {"get_current_context", "observe_screen", "tap", "tap_element", "scroll",
            "type_text", "press_key", "launch_app", "wait_for_text", "long_press_element",
            "swipe", "terminal", "find_tools"}
    out = [t for t in full
           if (t.get("function") or {}).get("name") in core]
    # find_tools 的 schema 定义在每个 tool catalog 里，这里补一份最小定义，避免依赖 App 代码。
    if not any((t.get("function") or {}).get("name") == "find_tools" for t in out):
        out.append({"type": "function", "function": {
            "name": "find_tools",
            "description": "按关键词查找工具；命中工具会在下一轮出现在工具列表里。",
            "parameters": {"type": "object",
                           "properties": {"query": {"type": "string"}},
                           "required": ["query"]}}})
    return out


def parse_args():
    ap = argparse.ArgumentParser()
    ap.add_argument("--base-url", default="http://127.0.0.1:18787")
    ap.add_argument("--tasks", default=str(HERE / "tasks_mobile.json"))
    ap.add_argument("--tools", default="full", choices=["full", "core"])
    ap.add_argument("--repeat", type=int, default=1, help="每条任务重复次数，取中位数消除抖动")
    ap.add_argument("--max-budget", type=int, default=12, help="全局步数上限；单任务 budget 优先")
    ap.add_argument("--env", default="success", choices=["success", "fail_once", "no_node"],
                    help="假环境策略：fail_once 用来测反思分支是否被触发")
    ap.add_argument("--pp-tps", type=float, default=DEFAULT_PP_TPS)
    ap.add_argument("--tg-tps", type=float, default=DEFAULT_TG_TPS)
    ap.add_argument("--timeout", type=float, default=180.0)
    ap.add_argument("--json-out", default="", help="把逐条结果写到这个 json 文件")
    ap.add_argument("--selftest", action="store_true", help="不联网，用假响应验证统计逻辑")
    return ap.parse_args()


def selftest():
    """固定脚本的假模型：第一步 observe，第二步 tap，第三步原样重放 tap，第四步收尾。"""
    script = [
        [("observe_screen", {})],
        [("tap_element", {"index": 1, "observation_id": "obs-1"})],
        [("tap_element", {"index": 1, "observation_id": "obs-1"})],
        [],
    ]
    state = {"i": 0}

    def fake(payload):
        i = state["i"]
        state["i"] += 1
        calls = script[min(i, len(script) - 1)]
        msg = {"content": "" if calls else "已经完成了。"}
        if calls:
            msg["tool_calls"] = [{"id": f"t{i}", "type": "function",
                                  "function": {"name": n, "arguments": json.dumps(a)}}
                                 for n, a in calls]
        return {"choices": [{"message": msg}],
                "usage": {"prompt_tokens": 500 + i * 200, "completion_tokens": 12}}

    task = {"id": "selftest", "say": "打开设置", "budget": 8,
            "expect_tools": ["observe_screen", "tap_element"]}
    row = run_task(task, fake, load_tools("core"), lambda t: t, "success", 8, 900.0, 14.0)
    print(json.dumps(row, ensure_ascii=False, indent=2))
    assert row["steps"] == 3, row
    assert row["dup_actions"] == 1, row
    assert row["done"] == "answer", row
    assert row["prompt_tokens"] == 500 + 700 + 900 + 1100, row
    print("selftest ok: steps / dup / 累计 prompt token 三项统计正确")


def main():
    args = parse_args()
    if args.selftest:
        selftest()
        return 0

    tasks = json.loads(pathlib.Path(args.tasks).read_text(encoding="utf-8"))["tasks"]
    tools = load_tools(args.tools)
    send = http_transport(args.base_url, args.timeout)

    rows = []
    for task in tasks:
        budget = min(int(task.get("budget") or args.max_budget), args.max_budget)
        runs = []
        for _ in range(max(1, args.repeat)):
            row = run_task(task, send, tools, lambda t: t, args.env, budget,
                           args.pp_tps, args.tg_tps)
            runs.append(row)
            print(f"  {task['id']:<18} steps={row['steps']:<3} prompt={row['prompt_tokens']:<6} "
                  f"dup={row['dup_actions']} {row['done']:<6} {row['tool_sequence']}")
        # 多次重复取中位数那条作为代表，避免单次抖动
        runs.sort(key=lambda r: r["prompt_tokens"])
        rows.append(runs[len(runs) // 2])

    print("\n=== 汇总 ===")
    s = summarize(rows)
    print(f"任务数 {s['tasks']}  正常收尾 {s['answers']}  预算内 {s['budget_ok']}")
    print(f"步数中位 {s['steps_med']:.0f}  最大 {s['steps_max']}  "
          f"重复动作 {s['dup_total']}")
    print(f"累计 prompt token 中位 {s['prompt_tokens_med']:.0f}  "
          f"折算端侧耗时中位 {s['est_device_s_med']:.1f}s "
          f"(prefill {args.pp_tps:.0f} t/s, decode {args.tg_tps:.1f} t/s)")

    if args.json_out:
        pathlib.Path(args.json_out).write_text(
            json.dumps({"env": args.env, "tools": args.tools, "summary": s, "rows": rows},
                       ensure_ascii=False, indent=2), encoding="utf-8")
    return 0


if __name__ == "__main__":
    sys.exit(main())
