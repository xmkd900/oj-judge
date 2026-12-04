#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
判题服务水平扩容实验。

目的：回答一个问题 —— **判题服务从 1 实例扩到 2 实例，吞吐是不是真的翻倍？**

方法
----
1. 提交 N 个**独立用户**的判题任务（每用户限流 10/分钟，所以用户数要够）
2. 等到队列清空、所有任务都出结论，记录总耗时
3. 计算吞吐 = N / 总耗时
4. 分别在 1 实例 / 2 实例下做同样的事

为什么要固定 N 而不是压一段时间
----
压一段时间测的是"提交 API 能塞多快"，那是写入路径的吞吐，跟判题算力无关。
判题是**异步**的，提交接口 2500 QPS 而判题只有 2 题/秒 —— 两者差三个数量级。
要衡量判题算力，必须让队列成为瓶颈，测量"这 N 个任务多久判完"。

用法
----
    python scale_bench.py --tasks 40 --label "1-instance"
"""
import argparse
import json
import subprocess
import sys
import time
import urllib.error
import urllib.request

BASE = "http://127.0.0.1:8121"
QUESTION_ID = None

# 一段必定 AC 的 A+B 代码（题目限制 2s / 256MB，Java 也在限时内）
AC_CODE = """import java.util.Scanner;
public class Main {
    public static void main(String[] args) {
        Scanner s = new Scanner(System.in);
        if (!s.hasNextInt()) return;
        int a = s.nextInt();
        int b = s.nextInt();
        System.out.println(a + b);
    }
}
"""


def call(method, path, body=None, token=None):
    url = BASE + path
    data = json.dumps(body).encode("utf-8") if body is not None else None
    req = urllib.request.Request(url, data=data, method=method)
    req.add_header("Content-Type", "application/json")
    if token:
        req.add_header("Authorization", "Bearer " + token)
    try:
        with urllib.request.urlopen(req, timeout=60) as resp:
            return json.loads(resp.read().decode("utf-8"))
    except urllib.error.HTTPError as e:
        try:
            return json.loads(e.read().decode("utf-8"))
        except Exception:
            return {"code": e.code, "message": "http error"}


def make_user(idx):
    """注册并登录一个用户，返回 token。"""
    account = "scale_%d_%d" % (int(time.time()) % 100000, idx)
    pwd = "1234"
    call("POST", "/api/user/register",
         {"userAccount": account, "userPassword": pwd, "checkPassword": pwd})
    r = call("POST", "/api/user/login",
             {"userAccount": account, "userPassword": pwd})
    if r.get("code") != 0:
        raise RuntimeError("登录失败: %s" % r)
    return r["data"]["accessToken"]


def prepare_question():
    """用管理员身份建一道 A+B 题，返回题目 id。"""
    global QUESTION_ID
    account = "scale_admin_%d" % (int(time.time()) % 100000)
    pwd = "1234"
    call("POST", "/api/user/register",
         {"userAccount": account, "userPassword": pwd, "checkPassword": pwd})

    # 提权成管理员
    subprocess.run([
        r"E:\MySQL\MySQL Server 8.0\bin\mysql.exe", "-uroot", "-p123456", "oj", "-e",
        "UPDATE user SET user_role='admin' WHERE user_account='%s'" % account
    ], capture_output=True)

    token = make_user(0) if False else None
    r = call("POST", "/api/user/login", {"userAccount": account, "userPassword": pwd})
    admin = r["data"]["accessToken"]

    r = call("POST", "/api/question/add", {
        "title": "SCALE A+B %d" % (int(time.time()) % 100000),
        "content": "输入两个整数，输出和。",
        "answer": "略",
        "samples": [{"input": "1 2", "output": "3", "explanation": ""}],
        "judgeCase": [
            {"input": "1 2", "output": "3"},
            {"input": "10 20", "output": "30"},
            {"input": "-5 5", "output": "0"},
        ],
        "judgeConfig": {"timeLimit": 2000, "memoryLimit": 268435456,
                        "stackLimit": 268435456},
    }, token=admin)
    if r.get("code") != 0:
        raise RuntimeError("建题失败: %s" % r)
    QUESTION_ID = r["data"]
    return QUESTION_ID


def queue_depth():
    """当前待判题队列深度（RabbitMQ 管理 API）。"""
    import base64
    req = urllib.request.Request(
        "http://127.0.0.1:15672/api/queues/%2F/oj.judge.task")
    req.add_header("Authorization",
                   "Basic " + base64.b64encode(b"guest:guest").decode())
    try:
        d = json.loads(urllib.request.urlopen(req, timeout=5).read())
        return d.get("messages", 0), d.get("consumers", 0)
    except Exception:
        return None, None


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--tasks", type=int, default=40, help="判题任务总数")
    ap.add_argument("--label", default="run", help="本次实验的标签")
    args = ap.parse_args()

    qid = prepare_question()
    print("题目 id = %s" % qid)

    depth, consumers = queue_depth()
    print("开始前队列深度=%s 消费者数=%s" % (depth, consumers))

    # 每用户 10 次/分钟限流，所以每个用户最多提交 10 个任务
    n_users = (args.tasks + 9) // 10
    print("需要 %d 个用户（每人限流 10/分钟）" % n_users)

    tokens = []
    for i in range(n_users):
        tokens.append(make_user(i))
    print("用户就绪")

    # ---- 提交阶段 ----
    submit_start = time.time()
    submitted = []
    for i in range(args.tasks):
        token = tokens[i % len(tokens)]
        r = call("POST", "/api/question/question_submit/do", {
            "questionId": qid,
            "language": "java",
            "code": AC_CODE,
        }, token=token)
        if r.get("code") == 0:
            submitted.append(r["data"])
        else:
            print("  提交失败(第%d个): %s" % (i + 1, r.get("message")))
    submit_elapsed = time.time() - submit_start
    print("提交完成：%d/%d 成功，耗时 %.2fs" % (len(submitted), args.tasks, submit_elapsed))

    if not submitted:
        print("没有成功提交的任务，退出")
        return 1

    # ---- 等待判完 ----
    # 轮询队列深度 + 逐条查状态，直到全部出结论
    drain_start = time.time()
    pending = set(submitted)
    last_report = 0
    while pending:
        time.sleep(1.0)
        done_now = []
        for sid in list(pending):
            r = call("GET", "/api/question/question_submit/get?id=%d" % sid,
                     token=tokens[submitted.index(sid) % len(tokens)])
            if r.get("code") == 0 and r["data"].get("status") in (2, 3):
                done_now.append(sid)
        for sid in done_now:
            pending.discard(sid)

        elapsed = time.time() - drain_start
        if elapsed - last_report >= 5:
            depth, consumers = queue_depth()
            print("  [%5.1fs] 已完成 %d/%d，队列剩余=%s，消费者=%s"
                  % (elapsed, len(submitted) - len(pending), len(submitted),
                     depth, consumers))
            last_report = elapsed

        if elapsed > 600:
            print("  超时（600s），放弃等待")
            break

    drain_elapsed = time.time() - drain_start
    total_elapsed = time.time() - submit_start
    finished = len(submitted) - len(pending)

    print("\n" + "=" * 60)
    print("实验标签        : %s" % args.label)
    print("提交任务数      : %d" % len(submitted))
    print("成功判完        : %d" % finished)
    print("提交耗时        : %.2fs" % submit_elapsed)
    print("判题耗时(排空)  : %.2fs" % drain_elapsed)
    print("端到端总耗时    : %.2fs" % total_elapsed)
    if drain_elapsed > 0:
        print("判题吞吐        : %.3f 题/秒" % (finished / drain_elapsed))
    print("=" * 60)

    # 输出机器可读的一行，方便汇总
    print("RESULT " + json.dumps({
        "label": args.label,
        "tasks": len(submitted),
        "finished": finished,
        "submit_s": round(submit_elapsed, 2),
        "drain_s": round(drain_elapsed, 2),
        "throughput": round(finished / drain_elapsed, 3) if drain_elapsed > 0 else 0,
    }, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    sys.exit(main())
