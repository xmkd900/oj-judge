#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
oj-judge 端到端功能回归测试。

覆盖：注册 / 登录 / 令牌刷新 / 题目 / 提交 / 判题（四种语言）/ 权限 / 限流。
全部走真实 HTTP，打在真实服务上，判题真的会起 Docker 容器。

用法：python e2e_test.py
"""
import json
import os
import sys
import time
import urllib.request
import urllib.error

# 默认打本机 8121（java -jar 启动的方式）。
# 用 docker compose 跑时端口可能不同，用 E2E_BASE 覆盖即可：
#   E2E_BASE=http://127.0.0.1:18121 python e2e_test.py
BASE = os.environ.get("E2E_BASE", "http://127.0.0.1:8121").rstrip("/")

PASS, FAIL, SKIP = [], [], []


def call(method, path, body=None, token=None, expect_code=0, raw=False):
    url = BASE + path
    data = json.dumps(body).encode("utf-8") if body is not None else None
    req = urllib.request.Request(url, data=data, method=method)
    req.add_header("Content-Type", "application/json")
    if token:
        req.add_header("Authorization", "Bearer " + token)
    try:
        with urllib.request.urlopen(req, timeout=120) as resp:
            text = resp.read().decode("utf-8")
            status = resp.status
            headers = dict(resp.headers)
    except urllib.error.HTTPError as e:
        text = e.read().decode("utf-8")
        status = e.code
        headers = dict(e.headers)

    if raw:
        return status, text, headers
    try:
        return json.loads(text)
    except Exception:
        raise AssertionError("返回不是 JSON (HTTP %s): %s" % (status, text[:300]))


def check(name, condition, detail=""):
    if condition:
        PASS.append(name)
        print("  PASS  %s" % name)
    else:
        FAIL.append((name, detail))
        print("  FAIL  %s   %s" % (name, detail))


def section(title):
    print("\n=== %s ===" % title)


def register_and_login(account, password="1234"):
    """注册（已存在则忽略），然后登录拿 token。"""
    call("POST", "/api/user/register", {
        "userAccount": account,
        "userPassword": password,
        "checkPassword": password,
    })
    r = call("POST", "/api/user/login", {
        "userAccount": account,
        "userPassword": password,
    })
    assert r.get("code") == 0, "登录失败: %s" % r
    return r["data"]["accessToken"]


def main():
    stamp = str(int(time.time()))[-6:]
    account = "e2e%s" % stamp

    # ------------------------------------------------------------------ 用户
    section("用户模块")
    r = call("POST", "/api/user/register", {
        "userAccount": account,
        "userPassword": "1234",
        "checkPassword": "1234",
    })
    check("注册新用户", r.get("code") == 0, str(r))

    r = call("POST", "/api/user/register", {
        "userAccount": account,
        "userPassword": "1234",
        "checkPassword": "1234",
    })
    check("重复注册被拒", r.get("code") != 0, str(r))

    r = call("POST", "/api/user/register", {
        "userAccount": "x" + stamp,
        "userPassword": "1234",
        "checkPassword": "9999",
    })
    check("两次密码不一致被拒", r.get("code") != 0, str(r))

    status, text, headers = call("POST", "/api/user/login", {
        "userAccount": account,
        "userPassword": "1234",
    }, raw=True)
    check("登录返回 200", status == 200, str(status))
    login = json.loads(text)
    token = login["data"]["accessToken"]
    check("登录返回 accessToken", bool(token))
    check("登录下发 refresh cookie",
          "refresh_token" in str(headers.get("Set-Cookie", "")),
          str(headers.get("Set-Cookie"))[:120])

    r = call("POST", "/api/user/login", {
        "userAccount": account,
        "userPassword": "wrongpass",
    })
    check("错误密码被拒", r.get("code") != 0, str(r))

    r = call("GET", "/api/user/get/login", token=token)
    # 返回的是脱敏 VO：没有 userAccount / 密码，只有 id / userName / userRole
    check("查询当前登录用户", r.get("code") == 0
          and r["data"].get("id") is not None
          and "userPassword" not in r["data"],
          str(r))

    r = call("GET", "/api/user/get/login")
    check("未登录查用户被拒", r.get("code") != 0, str(r))

    # ------------------------------------------------------------------ 题目
    section("题目模块")
    r = call("POST", "/api/question/list/page/vo", {"current": 1, "pageSize": 5})
    # 空库（新部署的 compose 环境）时列表为空是**正常**的，不算失败。
    # 这个脚本要能同时跑在"有百万数据的开发库"和"刚初始化的空库"上。
    empty_db = (r.get("code") == 0 and not r["data"].get("records"))
    check("题目列表（游客可访问）", r.get("code") == 0, str(r)[:200])
    if empty_db:
        SKIP.append("题目详情 / 搜索（空库）")
        print("  SKIP  题目详情与搜索 —— 库里还没有题目")
        sample_id = None
    else:
        sample_id = r["data"]["records"][0]["id"]

    if sample_id is not None:
        r = call("GET", "/api/question/get/vo?id=%d" % sample_id)
        check("题目详情", r.get("code") == 0, str(r)[:200])

        r = call("GET", "/api/question/get/vo?id=999999999")
        check("不存在题目返回错误而非崩溃", r.get("code") != 0, str(r)[:200])

    r = call("GET", "/api/question/tags")
    check("标签列表", r.get("code") == 0, str(r)[:200])

    r = call("POST", "/api/question/list/page/vo", {
        "current": 1, "pageSize": 5, "title": "CF1B"
    })
    check("标题前缀搜索", r.get("code") == 0, str(r)[:200])

    # ------------------------------------------------------------------ 判题
    section("判题模块（真实 Docker）")

    # 建一道 A+B 的题，用管理员账号
    admin = None
    for acct in ["admin_e2e_%s" % stamp]:
        try:
            admin = register_and_login(acct)
        except Exception as e:
            print("    (无法创建用户: %s)" % e)

    question_id = None
    if admin:
        # 直接提权成管理员
        import subprocess
        subprocess.run([
            r"E:\MySQL\MySQL Server 8.0\bin\mysql.exe", "-uroot", "-p123456", "oj", "-e",
            "UPDATE user SET user_role='admin' WHERE user_account='%s'" % acct
        ], capture_output=True)
        admin = register_and_login(acct)   # 重新登录，令牌里才有新角色

        r = call("POST", "/api/question/add", {
            "title": "E2E A+B %s" % stamp,
            "content": "输入两个整数，输出它们的和。",
            "answer": "略",
            "samples": [{"input": "1 2", "output": "3", "explanation": ""}],
            "judgeCase": [{"input": "1 2", "output": "3"}, {"input": "10 20", "output": "30"}],
            "judgeConfig": {"timeLimit": 2000, "memoryLimit": 268435456,
                            "stackLimit": 268435456},
        }, token=admin)
        check("创建题目", r.get("code") == 0, str(r)[:300])
        if r.get("code") == 0:
            question_id = r["data"]

    if question_id:
        solutions = {
            "java": ("public class Main {\n"
                     "  public static void main(String[] a) throws Exception {\n"
                     "    java.util.Scanner s = new java.util.Scanner(System.in);\n"
                     "    System.out.println(s.nextInt() + s.nextInt());\n"
                     "  }\n}"),
            "cpp": ("#include <iostream>\nint main(){int a,b;std::cin>>a>>b;std::cout<<a+b<<std::endl;return 0;}"),
            "go": ("package main\nimport \"fmt\"\nfunc main(){var a,b int;fmt.Scan(&a,&b);fmt.Println(a+b)}"),
            "python": "a,b=map(int,input().split())\nprint(a+b)\n",
        }

        for lang, code in solutions.items():
            r = call("POST", "/api/question/question_submit/do", {
                "questionId": question_id,
                "language": lang,
                "code": code,
            }, token=token)
            ok = r.get("code") == 0
            if not ok:
                check("%s 提交" % lang, False, str(r)[:300])
                continue
            submit_id = r["data"]

            # 轮询等判题结果
            verdict = None
            for _ in range(120):
                time.sleep(0.5)
                rr = call("GET", "/api/question/question_submit/get?id=%d" % submit_id,
                          token=token)
                if rr.get("code") == 0:
                    st = rr["data"].get("status")
                    if st in (2, 3):
                        verdict = rr["data"]
                        break
            if verdict is None:
                check("%s 判题" % lang, False, "120 次轮询仍无结论")
                continue
            ji = verdict.get("judgeInfo") or {}
            msg = ji.get("message")
            check("%s 答案正确 → 通过" % lang, msg == "通过",
                  "status=%s judgeInfo=%s" % (verdict.get("status"), ji))

        # 错误答案
        r = call("POST", "/api/question/question_submit/do", {
            "questionId": question_id,
            "language": "python",
            "code": "print(0)\n",
        }, token=token)
        if r.get("code") == 0:
            sid = r["data"]
            verdict = None
            for _ in range(120):
                time.sleep(0.5)
                rr = call("GET", "/api/question/question_submit/get?id=%d" % sid, token=token)
                if rr.get("code") == 0 and rr["data"].get("status") in (2, 3):
                    verdict = rr["data"]
                    break
            msg = (verdict or {}).get("judgeInfo", {}).get("message")
            check("错误答案 → 答案错误", msg == "答案错误", "got=%s" % msg)

        # 编译错误
        r = call("POST", "/api/question/question_submit/do", {
            "questionId": question_id,
            "language": "java",
            "code": "public class Main { this is not java }",
        }, token=token)
        if r.get("code") == 0:
            sid = r["data"]
            verdict = None
            for _ in range(120):
                time.sleep(0.5)
                rr = call("GET", "/api/question/question_submit/get?id=%d" % sid, token=token)
                if rr.get("code") == 0 and rr["data"].get("status") in (2, 3):
                    verdict = rr["data"]
                    break
            msg = (verdict or {}).get("judgeInfo", {}).get("message")
            check("语法错误 → 编译错误", msg == "编译错误", "got=%s" % msg)

        # 超时
        r = call("POST", "/api/question/question_submit/do", {
            "questionId": question_id,
            "language": "python",
            "code": "while True: pass\n",
        }, token=token)
        if r.get("code") == 0:
            sid = r["data"]
            verdict = None
            for _ in range(200):
                time.sleep(0.5)
                rr = call("GET", "/api/question/question_submit/get?id=%d" % sid, token=token)
                if rr.get("code") == 0 and rr["data"].get("status") in (2, 3):
                    verdict = rr["data"]
                    break
            msg = (verdict or {}).get("judgeInfo", {}).get("message")
            check("死循环 → 超时", msg == "超时", "got=%s" % msg)

        # 真 OOM：必须和超时区分开。
        # 曾经用"耗时是否接近时限"作为判据，会把某些死循环误报成内存超限；
        # 现在按内存峰值判定（真 OOM 会冲到容器上限附近，死循环只有几 MB）。
        r = call("POST", "/api/question/question_submit/do", {
            "questionId": question_id,
            "language": "python",
            "code": "a = []\nwhile True: a.append('x' * 10_000_000)\n",
        }, token=token)
        if r.get("code") == 0:
            sid = r["data"]
            verdict = None
            for _ in range(200):
                time.sleep(0.5)
                rr = call("GET", "/api/question/question_submit/get?id=%d" % sid, token=token)
                if rr.get("code") == 0 and rr["data"].get("status") in (2, 3):
                    verdict = rr["data"]
                    break
            msg = (verdict or {}).get("judgeInfo", {}).get("message")
            check("持续分配内存 → 内存超限（不与超时混淆）", msg == "内存超限", "got=%s" % msg)

        # 危险代码
        r = call("POST", "/api/question/question_submit/do", {
            "questionId": question_id,
            "language": "java",
            "code": "public class Main { public static void main(String[] a) { Runtime.getRuntime().exec(\"ls\"); } }",
        }, token=token)
        if r.get("code") == 0:
            sid = r["data"]
            verdict = None
            for _ in range(60):
                time.sleep(0.5)
                rr = call("GET", "/api/question/question_submit/get?id=%d" % sid, token=token)
                if rr.get("code") == 0 and rr["data"].get("status") in (2, 3):
                    verdict = rr["data"]
                    break
            msg = (verdict or {}).get("judgeInfo", {}).get("message")
            check("危险 API → 被拦截", msg == "代码包含危险操作", "got=%s" % msg)

        # ------------------------------------------------------------------ 限流
        section("限流")
        hits = []
        for i in range(13):
            rr = call("POST", "/api/question/question_submit/do", {
                "questionId": question_id,
                "language": "python",
                "code": "print(3)\n",
            }, token=token)
            hits.append(rr.get("code"))
        allowed = sum(1 for c in hits if c == 0)
        limited = sum(1 for c in hits if c != 0)
        check("限流阈值生效（10/分钟）", allowed <= 10 and limited >= 1,
              "allowed=%d limited=%d" % (allowed, limited))

    # ------------------------------------------------------------------ 提交记录
    section("提交记录")
    r = call("POST", "/api/question/question_submit/list/page",
             {"current": 1, "pageSize": 10}, token=token)
    check("查询自己的提交记录", r.get("code") == 0, str(r)[:200])

    r = call("POST", "/api/question/question_submit/list/page",
             {"current": 1, "pageSize": 10})
    check("未登录查提交记录被拒", r.get("code") != 0, str(r)[:200])

    # ------------------------------------------------------------------ 帖子
    section("帖子与点赞")
    # 发帖必须挂在某道题下，所以这里用本轮新建的那道题；
    # 如果连建题都没成功（比如没有管理员），就跳过而不是报失败。
    if question_id:
        r = call("POST", "/api/post/add", {
            "questionId": question_id,
            "content": "E2E 测试帖子 %s" % stamp,
        }, token=token)
        check("发帖", r.get("code") == 0, str(r)[:200])
        if r.get("code") == 0:
            post_id = r["data"]
            r = call("GET", "/api/post/list?questionId=%d" % question_id)
            check("游客可看帖子列表", r.get("code") == 0, str(r)[:200])

            # 连续点赞 5 次，计数只该 +1（接口用 @RequestParam，不是 JSON body）
            codes = []
            for _ in range(5):
                rr = call("POST", "/api/post/thumb?postId=%d" % post_id, token=token)
                codes.append(rr.get("code"))
            check("发布点赞不报错", all(c == 0 for c in codes), str(codes))

            r = call("GET", "/api/post/list?questionId=%d" % question_id)
            if r.get("code") == 0:
                records = (r["data"] or {}).get("records") or []
                mine = [p for p in records if p.get("id") == post_id]
                thumb = mine[0].get("thumbNum") if mine else None
                check("重复点赞只计一次", thumb == 1, "thumbNum=%s" % thumb)
    else:
        SKIP.append("帖子与点赞（本轮未建成题目）")
        print("  SKIP  帖子与点赞 —— 本轮没有可用的题目")

    # ------------------------------------------------------------------ 汇总
    print("\n" + "=" * 60)
    print("通过 %d  失败 %d  跳过 %d" % (len(PASS), len(FAIL), len(SKIP)))
    if SKIP:
        print("\n跳过项（环境所限，不是缺陷）：")
        for s in SKIP:
            print("  - %s" % s)
    if FAIL:
        print("\n失败项：")
        for name, detail in FAIL:
            print("  - %s\n    %s" % (name, detail))
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
