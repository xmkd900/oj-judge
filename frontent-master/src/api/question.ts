import request, { BaseResponse, unwrap } from "@/api/request";

/**
 * 题目相关接口。
 *
 * 两个关键点：
 * 1. 全部走 @/api/request 实例，因此自动带 Authorization 头、401 时自动刷新令牌。
 *    （之前这些页面直接用 generated/ 里的服务，走的是裸 axios，token 根本带不上）
 * 2. 类型按「后端将要实现的契约」定义，不依赖 generated/ 里那份过时的模型。
 */

// ------------------------------------------------------------------ 类型

/** 判题配置。timeLimit 单位毫秒，memoryLimit 单位字节 */
export interface JudgeConfig {
  timeLimit?: number;
  memoryLimit?: number;
  stackLimit?: number;
}

/** 一个判题用例。保密，只有作者本人或管理员能拿到，用来真正判定对错 */
export interface JudgeCase {
  input?: string;
  output?: string;
}

/**
 * 一道题的示例（样例），对应洛谷题面里的"输入样例 / 输出样例"。
 *
 * 它和 JudgeCase 是两回事：
 *   示例     —— 公开给所有做题的人，1~3 个，用来理解题意
 *   判题用例 —— 保密，可能几十个含边界数据，用来真正判分
 * 混用的话边界数据就泄露了，题目失去区分度。
 */
export interface SampleCase {
  input?: string;
  output?: string;
  /** 样例说明，可空。比如"1 和 2 相加得到 3" */
  explanation?: string;
}

/** 判题结果 */
export interface JudgeInfo {
  message?: string;
  /** 运行耗时（毫秒），由容器内打点算出，不含容器启停 */
  time?: number;
  /** 峰值内存（字节） */
  memory?: number;
  /** 编译 / 运行的原始报错（stderr），只在失败时才有值 */
  errorMessage?: string;
}

/**
 * 题目脱敏视图：不含 answer、judgeCase（敏感字段，只有作者本人或管理员能拿到）。
 *
 * 字段只保留前端真正消费的那些，与 API.md 3.1 的定义严格对齐。
 * 裁剪掉的字段（userId / userVO / thumbNum / favourNum / updateTime）登记在
 * API.md 的「预留字段」表里，将来要用再加回来。
 *
 * 注意 judgeConfig 在这里是对象，在完整实体 Question 里是 JSON 字符串。
 */
export interface QuestionVO {
  id?: number;
  title?: string;
  content?: string;
  /** 示例（样例），公开 */
  samples?: SampleCase[];
  tags?: string[];
  submitNum?: number;
  acceptedNum?: number;
  judgeConfig?: JudgeConfig;
  createTime?: string;
}

/** 题目完整实体：含答案与测试用例，仅作者本人或管理员可获取 */
export interface Question {
  id?: number;
  title?: string;
  content?: string;
  /**
   * 标签数组。注意不是 JSON 字符串了 ——
   * question 表的 tags 列已删除，标签唯一来源是 question_tag 关联表，
   * 后端查询后挂在 tagList 上返回，直接就是数组。
   */
  tagList?: string[];
  answer?: string;
  submitNum?: number;
  acceptedNum?: number;
  /** 示例，JSON 字符串，前端需自行 parse */
  samples?: string;
  /** JSON 字符串 */
  judgeCase?: string;
  /** JSON 字符串 */
  judgeConfig?: string;
  thumbNum?: number;
  favourNum?: number;
  userId?: number;
  createTime?: string;
  updateTime?: string;
}

export interface QuestionQueryRequest {
  current?: number;
  pageSize?: number;
  sortField?: string;
  sortOrder?: string;
  id?: number;
  title?: string;
  tags?: string[];
}

export interface QuestionAddRequest {
  title?: string;
  content?: string;
  tags?: string[];
  answer?: string;
  judgeCase?: JudgeCase[];
  judgeConfig?: JudgeConfig;
}

export interface QuestionEditRequest extends QuestionAddRequest {
  id?: number;
}

export interface QuestionSubmitAddRequest {
  questionId?: number;
  language?: string;
  code?: string;
}

export interface QuestionSubmitQueryRequest {
  current?: number;
  pageSize?: number;
  sortField?: string;
  sortOrder?: string;
  /** 按提交记录主键精确查 */
  id?: number;
  questionId?: number;
  /** 仅管理员生效；普通用户无论传什么都只看得到自己的 */
  userId?: number;
  language?: string;
  status?: number;
}

export interface QuestionSubmitVO {
  id?: number;
  questionId?: number;
  /** 题目标题，列表页用来让用户认出是哪道题；题目被删除时为 null */
  questionTitle?: string;
  userId?: number;
  /** 提交者账号，管理员视角下有区分意义 */
  userAccount?: string;
  language?: string;
  /**
   * 源代码。
   * 列表接口不返回（省带宽）；详情接口在「本人或管理员」时才返回值，
   * 否则为 null。
   */
  code?: string;
  /** 0 等待中 / 1 判题中 / 2 成功 / 3 失败 */
  status?: number;
  judgeInfo?: JudgeInfo;
  createTime?: string;
}

/**
 * 分页结果。
 * MyBatis-Plus 的 Page 实际还会返回 size/current/pages/orders 等字段，
 * 但前端只用到 records 和 total，其余标为可选。
 */
export interface PageResult<T> {
  records: T[];
  total: number;
  size?: number;
  current?: number;
  pages?: number;
}

// ------------------------------------------------------------------ 接口

/** 一个标签及其使用次数 */
export interface TagVO {
  tag: string;
  count: number;
}

/**
 * 全部已使用的标签及使用次数，供题目筛选的下拉框使用。
 * 有了它就不用让用户手打标签，从源头避免 "Java"/"java" 同义词混乱。
 */
export async function listAllTags(): Promise<TagVO[]> {
  const res = await request.get<BaseResponse<TagVO[]>>("/api/question/tags");
  return unwrap(res.data);
}

/** 分页查询题目（脱敏），无需登录 */
export async function listQuestionVoByPage(
  params: QuestionQueryRequest
): Promise<PageResult<QuestionVO>> {
  const res = await request.post<BaseResponse<PageResult<QuestionVO>>>(
    "/api/question/list/page/vo",
    params
  );
  return unwrap(res.data);
}

/** 查询题目详情（脱敏） */
export async function getQuestionVoById(id: number | string): Promise<QuestionVO> {
  const res = await request.get<BaseResponse<QuestionVO>>("/api/question/get/vo", {
    params: { id },
  });
  return unwrap(res.data);
}

/** 分页查询题目（含答案），管理员 */
export async function listQuestionByPage(
  params: QuestionQueryRequest
): Promise<PageResult<Question>> {
  const res = await request.post<BaseResponse<PageResult<Question>>>(
    "/api/question/list/page",
    params
  );
  return unwrap(res.data);
}

/** 查询题目完整信息（含答案、测试用例），仅作者本人或管理员 */
export async function getQuestionById(id: number | string): Promise<Question> {
  const res = await request.get<BaseResponse<Question>>("/api/question/get", {
    params: { id },
  });
  return unwrap(res.data);
}

/** 创建题目 */
export async function addQuestion(
  payload: QuestionAddRequest
): Promise<number | undefined> {
  const res = await request.post<BaseResponse<number>>(
    "/api/question/add",
    payload
  );
  return unwrap(res.data);
}

/** 编辑题目（作者本人或管理员） */
export async function editQuestion(
  payload: QuestionEditRequest
): Promise<boolean | undefined> {
  const res = await request.post<BaseResponse<boolean>>(
    "/api/question/edit",
    payload
  );
  return unwrap(res.data);
}

/** 更新题目（管理员通道，不校验归属） */
export async function updateQuestion(
  payload: QuestionEditRequest
): Promise<boolean | undefined> {
  const res = await request.post<BaseResponse<boolean>>(
    "/api/question/update",
    payload
  );
  return unwrap(res.data);
}

/** 删除题目 */
export async function deleteQuestion(id: number): Promise<boolean | undefined> {
  const res = await request.post<BaseResponse<boolean>>("/api/question/delete", {
    id,
  });
  return unwrap(res.data);
}

/** 提交代码。返回提交记录 id；判题是异步的，需要轮询查结果 */
export async function doQuestionSubmit(
  payload: QuestionSubmitAddRequest
): Promise<number | undefined> {
  const res = await request.post<BaseResponse<number>>(
    "/api/question/question_submit/do",
    payload
  );
  return unwrap(res.data);
}

/**
 * 分页查询提交记录。
 *
 * 注意：后端对普通用户强制收窄为「只看自己的」，这里传 userId 也不会生效。
 */
export async function listQuestionSubmitByPage(
  params: QuestionSubmitQueryRequest
): Promise<PageResult<QuestionSubmitVO>> {
  const res = await request.post<BaseResponse<PageResult<QuestionSubmitVO>>>(
    "/api/question/question_submit/list/page",
    params
  );
  return unwrap(res.data);
}

/** 按 id 查单条提交记录。本人或管理员，给提交后的结果轮询用 */
export async function getQuestionSubmitById(
  id: number
): Promise<QuestionSubmitVO> {
  const res = await request.get<BaseResponse<QuestionSubmitVO>>(
    "/api/question/question_submit/get",
    { params: { id } }
  );
  return unwrap(res.data);
}

/**
 * 判题结论是否为「通过」。
 *
 * 用 status（2=通过）判断，而不是拿 judgeInfo.message 去比对文案 ——
 * message 是给用户看的文字，哪天改成「通过啦」判断就失效了。
 * 数字状态才是稳定的契约。
 */
export function isAccepted(status?: number): boolean {
  return status === 2;
}

/**
 * 提交状态：0 等待中 / 1 判题中 / 2 成功 / 3 失败。
 *
 * <p>这是数据库里存的<b>数字</b>，直接渲染到页面上用户看到的就是 0/1/2/3，
 * 完全不知道什么意思。所有要展示状态的地方都必须经过这里转成人话。
 */
export const SUBMIT_STATUS_TEXT: Record<number, string> = {
  0: "等待中",
  1: "判题中",
  2: "成功",
  3: "失败",
};

/**
 * 状态对应的标签颜色。
 *
 * <p>注意这里和「判题结论」是两回事：
 * 状态只表示"判完了没有"，结论（Accepted / 编译错误 / 超时……）才表示对错。
 * 一条「失败」的记录，结论可能是 Wrong Answer，也可能是编译错误。
 */
export const SUBMIT_STATUS_COLOR: Record<number, string> = {
  0: "gray",
  1: "arcoblue",
  2: "green",
  3: "red",
};

/** 状态数字 -> 人话；未知值返回"未知"而不是把数字露出去 */
export function formatSubmitStatus(status?: number): string {
  if (status === undefined || status === null) {
    return "未知";
  }
  return SUBMIT_STATUS_TEXT[status] ?? "未知";
}

/**
 * 结论是否为「判题服务异常」（平台侧问题，不是用户代码错了）。
 *
 * <p>⚠️ 这个判断<b>只能按文案</b>：后端 `judgeInfo` 里只有 `message` 一个字符串，
 * 没有类似 `status` 的稳定枚举码。所以这里把文案收在一个地方，
 * 后端哪天改字，只改这一处。
 *
 * <p>为什么值得单独抽出来：它决定了 UI 用<b>橙色</b>还是<b>红色</b>。
 * 判题服务异常是我方的问题（Docker 没起、沙箱崩了），用户重新提交就行；
 * 标成红色会让用户以为是自己代码写错了，白排查半天。
 *
 * <p>理想做法是让后端在 `JudgeInfo` 里加一个 `status` 枚举字段，
 * 前端就不必依赖文案了 —— 已在已知局限里记了一笔。
 */
export function isSystemError(message?: string): boolean {
  return message === "判题服务异常";
}

/**
 * 各语言的初始代码模板。
 *
 * 为什么必须有这个：判题沙箱把源码写成固定文件名再编译，
 *   Java   -> Main.java，所以 public 类名必须是 **Main**
 *   C++    -> main.cpp，入口是 main()
 *   Go     -> main.go，必须是 package main + func main()
 *   Python -> main.py，无需特定入口
 *
 * 编辑器如果一开始是空的，用户很容易从 LeetCode 之类的地方复制
 * `class Solution` 过来 —— 文件名对不上，javac 直接报编译错误，
 * 而用户只看到"编译错误"四个字，完全不知道是类名问题。
 * 给一份能直接跑的模板，从源头避免这类低级失败。
 */
export const CODE_TEMPLATES: Record<string, string> = {
  // 模板里用 Scanner 只是因为它是最好懂的写法，不是要求。
  // 想用 BufferedReader / 快读模板 / 任何方式都行，能读标准输入即可。
  java: `// 入口类必须是 Main，且不能有 package 声明
import java.util.Scanner;

public class Main {
    public static void main(String[] args) {
        Scanner sc = new Scanner(System.in);
        // 在这里写你的代码
    }
}
`,
  cpp: `// 入口是 main()
#include <iostream>
using namespace std;

int main() {
    // 在这里写你的代码
    return 0;
}
`,
  go: `// 必须是 package main 且包含 func main()
package main

import "fmt"

func main() {
    // 在这里写你的代码
}
`,
  // Python 不需要特定入口，但缩进必须是空格或制表符之一，别混用。
  // input() 读一行、sys.stdin.read() 一次读完都行，判题不限制方式。
  python: `# Python 3。从标准输入读、向标准输出写即可，读写方式不限
import sys


def main():
    data = sys.stdin.read().split()
    # 在这里写你的代码


if __name__ == "__main__":
    main()
`,
};

/**
 * 各语言的**硬性约束**，显示在编辑器上方。
 *
 * <p>只写"必须怎样"，不写"建议用什么读输入" ——
 * 判题只要求程序从标准输入读数据、向标准输出写答案，
 * 用 Scanner 还是 BufferedReader 还是手写快读，是答题人的自由。
 */
export const LANGUAGE_TIPS: Record<string, string> = {
  java: "入口类必须是 Main，不能有 package 声明。从标准输入读、向标准输出写即可，读写方式不限。",
  cpp: "入口是 main()。从标准输入读、向标准输出写即可，读写方式不限。",
  go: "必须是 package main 且包含 func main()。从标准输入读、向标准输出写即可，读写方式不限。",
  python:
    "文件名为 main.py（Python 3）。从标准输入读、向标准输出写即可，读写方式不限。" +
    "注意缩进不要混用空格和制表符。",
};

/** 取某语言的初始模板；未知语言返回空串 */
export function getCodeTemplate(language?: string): string {
  return language ? (CODE_TEMPLATES[language] ?? "") : "";
}
