# 压测工具

两个脚本都只用 Python 标准库，不装依赖，`python xxx.py` 直接跑。

| 脚本 | 用途 |
|---|---|
| `bench.py` | 接口压测：多线程 + keep-alive，统计 P50/P90/P95/P99/max 与吞吐。用于 A~H 各场景 |
| `scale_bench.py` | 判题扩容实验：提交**固定数量**的任务，测判题吞吐，对比 1 实例 vs 2 实例 |

## bench.py

```bash
# 场景 A：题目列表首屏
python bench.py --name A --method POST --path "/api/question/list/page/vo" \
  --body '{"current":1,"pageSize":15}' --threads 64 --duration 30 --warmup 8

# 场景 B/C：详情命中 vs 未命中
python bench.py --name B --method GET --path "/api/question/get/vo?id=1" --threads 64 --duration 20
```

> Git Bash 下必须 `export MSYS_NO_PATHCONV=1`，
> 否则 `/api/...` 会被改写成 Windows 路径，服务端收到错误路径直接 400。

## scale_bench.py

```bash
# 1 实例
python scale_bench.py --tasks 40 --label "1-instance"
# 起第 2 个实例（记得 --judge.recovery.enabled=false），再跑
python scale_bench.py --tasks 40 --label "2-instance"
```

**为什么它和 bench.py 不是一回事**：压一段时间测的是"提交 API 能塞多快"，
那是写入路径的吞吐，跟判题算力无关（两者差三个数量级）。
要衡量判题算力，必须让队列成为瓶颈，测"N 个任务多久判完"。

实测结果见 [PERFORMANCE.md](../PERFORMANCE.md) 第 6 节。
