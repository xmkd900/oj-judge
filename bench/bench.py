# -*- coding: utf-8 -*-
"""
轻量 HTTP 压测工具：多线程 + keep-alive 连接，统计 P50/P90/P95/P99/max 与吞吐。

为什么自己写而不用 JMeter：
- 场景要脚本化编排（多用户登录、随机不存在 id 等），Python 一把梭；
- 只测延迟分位数与相对吞吐，本机自压（客户端与服务共享 CPU），
  绝对数字有折损，看场景间的相对差距 —— 报告里已注明这一局限。

用法：
  python bench.py --name 场景名 --method POST --path /api/xxx --body '{"a":1}' \
      --threads 64 --duration 30 [--warmup 5] [--tokens file1,file2] [--random-missing]
"""
import argparse
import http.client
import json
import random
import statistics
import sys
import threading
import time
from urllib.parse import urlparse

HOST = "localhost"
PORT = 8121


def percentile(sorted_lat, p):
    if not sorted_lat:
        return 0
    idx = min(len(sorted_lat) - 1, int(round(p / 100.0 * (len(sorted_lat) - 1))))
    return sorted_lat[idx]


class Worker(threading.Thread):
    def __init__(self, args, deadline, warmup_end, latencies, errors, lock):
        super().__init__(daemon=True)
        self.args = args
        self.deadline = deadline
        self.warmup_end = warmup_end
        self.latencies = latencies
        self.errors = errors
        self.lock = lock
        self.token = None

    def run(self):
        conn = http.client.HTTPConnection(HOST, PORT, timeout=10)
        while time.time() < self.deadline:
            path, body, headers = self.build_request()
            t0 = time.perf_counter()
            try:
                conn.request(self.args.method, path, body=body, headers=headers)
                resp = conn.getresponse()
                data = resp.read()
                dt = (time.perf_counter() - t0) * 1000
                if resp.status != 200:
                    raise RuntimeError(f"http {resp.status}: {data[:80]}")
                if time.time() >= self.warmup_end:  # 预热期不计入统计
                    with self.lock:
                        self.latencies.append(dt)
            except Exception as e:
                # 连接被服务端断开则重建，其余错误计数
                try:
                    conn.close()
                except Exception:
                    pass
                conn = http.client.HTTPConnection(HOST, PORT, timeout=10)
                with self.lock:
                    self.errors.append(str(e)[:100])
        conn.close()

    def build_request(self):
        headers = {"Content-Type": "application/json"}
        body = None
        path = self.args.path
        if self.token:
            headers["Authorization"] = f"Bearer {self.token}"
        if self.args.body:
            body = self.args.body
        if self.args.random_missing:
            # 每次换一个不存在的大 id：missing 标记无法命中 → 每请求都打到数据库
            path = self.args.path + str(random.randint(200_000_000, 900_000_000))
        if self.args.login_user:
            body = json.dumps({
                "userAccount": self.args.login_user,
                "userPassword": "1234",
            })
        return path, body, headers


def load_tokens(token_files):
    tokens = []
    for f in token_files:
        tokens.extend([t for t in open(f, encoding="utf-8").read().splitlines() if t.strip()])
    return tokens


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--name", required=True)
    ap.add_argument("--method", default="GET")
    ap.add_argument("--path", required=True)
    ap.add_argument("--body", default=None)
    ap.add_argument("--body-file", default=None, help="从文件读请求体")
    ap.add_argument("--threads", type=int, default=64)
    ap.add_argument("--duration", type=float, default=30)
    ap.add_argument("--warmup", type=float, default=5)
    ap.add_argument("--tokens", default=None, help="逗号分隔的 token 文件，token 按线程轮询")
    ap.add_argument("--random-missing", action="store_true")
    ap.add_argument("--login-user", default=None, help="该用户反复登录（BCrypt 场景）")
    args = ap.parse_args()

    tokens = []
    if args.tokens:
        tokens = load_tokens(args.tokens.split(","))
    if args.body_file:
        args.body = open(args.body_file, encoding="utf-8").read()

    latencies, errors = [], []
    lock = threading.Lock()
    stop_at = time.time() + args.duration + args.warmup
    warmup_end = time.time() + args.warmup

    threads = []
    for i in range(args.threads):
        w = Worker(args, stop_at, warmup_end, latencies, errors, lock)
        if tokens:
            w.token = tokens[i % len(tokens)]
        threads.append(w)
    t_start = time.time()
    for t in threads:
        t.start()
    for t in threads:
        t.join()
    elapsed = time.time() - t_start - args.warmup

    lat = sorted(latencies)
    result = {
        "name": args.name,
        "threads": args.threads,
        "duration_s": round(elapsed, 1),
        "requests": len(lat),
        "errors": len(errors),
        "qps": round(len(lat) / elapsed, 1) if elapsed > 0 else 0,
        "avg_ms": round(statistics.mean(lat), 1) if lat else 0,
        "p50_ms": round(percentile(lat, 50), 1),
        "p90_ms": round(percentile(lat, 90), 1),
        "p95_ms": round(percentile(lat, 95), 1),
        "p99_ms": round(percentile(lat, 99), 1),
        "max_ms": round(max(lat), 1) if lat else 0,
    }
    print(json.dumps(result, ensure_ascii=False))
    if errors:
        from collections import Counter
        top = Counter(errors).most_common(3)
        print("top-errors:", top, file=sys.stderr)


if __name__ == "__main__":
    main()
