# oj-judge 接口文档

> 📘 **不懂 Spring Security / JWT？先看 [`SECURITY-TUTORIAL.md`](./SECURITY-TUTORIAL.md)**
>   
> 那份文档从"为什么要两个令牌"讲起，逐帧拆讲解了注册/登录/刷新/登出的完整流程。
>   
> 本文是接口速查，只讲"传什么、返回什么"。

## 阅读前必读

### 实现状态

| 标记         | 含义                                                |
| ---------- | ------------------------------------------------- |
| ✅ **已实现**  | 后端已有可工作代码，本文定义与代码一致                               |
| 🚧 **未实现** | 后端还没有。前端 `src/api/question.ts` **已在调用**，本文是待实现的契约 |

**当前进度**：用户模块 6 个接口 ✅；题目模块 8 个接口 + 提交记录 2 个接口 ✅；
  
**管理员模块（§5）仍未实现**，判题沙箱也未接入（提交后状态停在"等待中"）。

### 契约设计约定（写后端前必读）

1. **一个接口一个 DTO**。不用"万能大类"承载所有字段。
     
   共用字段靠**继承**复用（如分页字段放 `PageRequest` 基类），权限边界靠**拆分类**隔开。
2. **VO 只保留消费方真正用到的字段**。没用到的不写 —— 加字段永远比删字段容易。
     
   所有裁剪掉的字段统一登记在 [§7.3 预留字段](#73-预留字段暂不返回)。
3. **实体不裁剪**。`GET /question/get` 这类返回数据库实体的接口，字段与表一一对应，不做删减；
     
   脱敏靠 VO，不靠改实体。
4. **DTO 的字段清单 = 这个接口的攻击面**。多写一个字段就多一处要防守：
     
   `update/my` 的 DTO 里**故意没有 `id` 和 `userRole`**，就是为了防止普通用户伪造字段给自己提权。

### 更新类接口的字段约定（务必遵守）

所有 `edit` / `update` / `updateMy` 这类"改已有数据"的接口，一律遵循：

| 客户端传的值 | 含义 |
|---|---|
| **字段不传**（`null`） | **不修改** —— 保留数据库里的原值 |
| 空字符串 `""` / 空数组 `[]` | **显式清空** |
| 有值 | 更新 |

> ⚠️ 早期实现是无脑 `old.setXxx(dto.getXxx())`，前端少传一个字段就把原值覆盖成 `null`，
> **而且不报错** —— 属于最难排查的静默数据丢失。最危险的一次是编辑题目时没传 `tags`，
> 结果 `replaceTags(id, null)` 把这道题的所有标签清空了。

配套两个机制：

1. **服务端逐字段判空**并统计 `dirty`：一个字段都没传就抛 `40000 没有需要更新的字段`，
   避免发出一次无意义的 UPDATE。
2. **校验分组**：创建时必填的字段，编辑时必须变成可选，否则"只改一个字段"根本发不出去。
   ```java
   public interface OnCreate {}
   @NotBlank(groups = OnCreate.class) private String title;

   @PostMapping("/add")    // 创建：title/content 必填
   public ... add(@RequestBody @Validated(QuestionAddDTO.OnCreate.class) QuestionAddDTO dto)

   @PostMapping("/edit")   // 编辑：全部可选，只有 id 必填
   public ... edit(@RequestBody @Validated QuestionEditDTO dto)
   ```

---

## 1. 基础约定

### 1.1 服务地址

| 服务            | 地址                                                         |
| ------------- | ---------------------------------------------------------- |
| 后端            | `http://localhost:8121`（`application.yml` 的 `server.port`） |
| 前端 dev server | `http://localhost:8080`（Vite）                              |

### 1.2 统一响应结构

```java
public class BaseResponse<T> {
    private int code;      // 0 成功
    private String message;
    private T data;
}
```

**判断成功的唯一标准是 `code === 0`。**

> ⚠️ 不要只看 HTTP 状态码。认证相关异常后端返回 **401 / 403**，但响应体结构不变；
>   
> 业务失败则返回 200 + 非 0 code。两种都要处理。

### 1.3 请求头速查

| 接口                             | `Content-Type`               | `Authorization`          | Cookie                             |
| ------------------------------ | ---------------------------- | ------------------------ | ---------------------------------- |
| `/user/register`、`/user/login` | `application/json`           | ❌                        | 响应会 `Set-Cookie`                   |
| `/user/refresh`                | 不发 body                      | ❌                        | ✅ **必须带**（`withCredentials: true`） |
| 其余需登录接口                        | `application/json`（有 body 时） | ✅ `Bearer <accessToken>` | 浏览器自动带                             |

Cookie 是 `HttpOnly` + `SameSite=Lax`，**JS 读不到，也不需要读**。

### 1.4 鉴权（简述）

| 令牌            | 有效期   | 下发方式                   | 用途                        |
| ------------- | ----- | ---------------------- | ------------------------- |
| Access Token  | 15 分钟 | 响应体                    | 放 `Authorization` 头       |
| Refresh Token | 14 天  | `Set-Cookie`（HttpOnly） | 只能在 `/user/refresh` 换新 AT |

前端遇 **401** 的标准动作：`/api/user/refresh` → 换新 AT → 重放原请求；refresh 也失败才跳登录页。
  
已封装在 `src/api/request.ts` 的响应拦截器里。

### 1.5 错误码

| code              | HTTP    | 含义                 |
| ----------------- | ------- | ------------------ |
| `0`               | 200     | 成功                 |
| `40000`           | 200     | 请求参数错误（含校验失败的具体提示） |
| `40100`           | **401** | 未登录                |
| `40101`           | **403** | 无权限                |
| `40102`           | **401** | 账号或密码错误            |
| `40103`           | 200     | 注册失败（账号已存在）        |
| `40110` / `40111` | **401** | 令牌已过期 / 无效         |
| `40400`           | 200     | 数据不存在              |
| `50000`           | 200     | 系统内部异常             |

### 1.6 分页基类 `PageRequest`

所有分页查询的 DTO 都继承它，不单独重复声明这四个字段。

```java
@Data
public class PageRequest {
    private long current = 1;
    private long pageSize = 10;
    private String sortField;
    private String sortOrder = "ascend";   // ascend / descend
}
```

> 前端实际只消费响应的 `records` 和 `total`。
>   
> `size` / `current` / `pages` / `orders` 等是 MyBatis-Plus `Page` 的内部字段，前端一律没用到。

---

## 2. 用户模块 ✅ 已实现

前缀 `/api/user`。以下 DTO / VO **与后端代码完全一致**。

### 2.1 用户注册 `POST /api/user/register` ✅

**公开**。

请求体 —— `UserRegisterDTO`：

```java
@Data
public class UserRegisterDTO implements Serializable {
    @NotEmpty(message = "用户账号不能为空")
    private String userAccount;      // 必填，服务端再校验长度 >= 4

    @NotEmpty(message = "用户密码不能为空")
    private String userPassword;     // 必填，服务端再校验长度 >= 8

    @NotEmpty(message = "用户确认密码不能为空")
    private String checkPassword;    // 必填，必须等于 userPassword
}
```

三个字段前端**全部会传**。

响应 `data`：新用户 id（number）

```bash
curl -X POST http://localhost:8121/api/user/register \
  -H "Content-Type: application/json" \
  -d '{"userAccount":"zhangsan","userPassword":"12345678","checkPassword":"12345678"}'
# {"code":0,"data":1,"message":"ok"}
```

服务端自动补：`user_name` = 账号、`user_role` = `user`、密码经 **BCrypt** 加密入库。

---

### 2.2 用户登录 `POST /api/user/login` ✅

**公开**。

请求体 —— `UserLoginDTO`：

```java
@Data
public class UserLoginDTO implements Serializable {
    @NotEmpty(message = "用户账号不能为空")
    private String userAccount;      // 必填，前端传

    @NotEmpty(message = "用户密码不能为空")
    private String userPassword;     // 必填，前端传
}
```

响应头：

```
Set-Cookie: refresh_token=<JWT>; Path=/api/user; Max-Age=1209600; HttpOnly; SameSite=Lax
```

响应 `data` —— `LoginResponseVO`：

```java
@Data
public class LoginResponseVO implements Serializable {
    private String accessToken;   // 前端存内存 + localStorage
    private Long expiresIn;       // 有效期（秒），默认 900；前端用于提前判断要不要刷新
    private UserLoginVO user;     // 见 2.6
}
```

---

### 2.3 刷新令牌 `POST /api/user/refresh` ✅

**公开**，且是个异类：

- **没有请求体**（refresh token 从 Cookie 读，所以不定义 DTO）
- **不需要 `Authorization` 头**（AT 恰恰是它要换新的东西）
- 前端必须带 Cookie（`withCredentials: true`）

响应头下发一张**新的** `refresh_token`（旧的同时作废，即轮换）。

响应 `data` —— `TokenResponseVO`：

```java
@Data
public class TokenResponseVO implements Serializable {
    private String accessToken;
    private Long expiresIn;
}
```

失败返回 `40111`，前端清本地态跳登录页。

---

### 2.4 退出登录 `POST /api/user/logout` ✅

**需登录**。**无请求体、无 DTO**。

服务端做三件事：吊销该设备 refresh token、把当前 AT 加入 Redis 黑名单、清除 Cookie。
  
所以登出后那张**没过期的 AT 也会立刻失效**。

响应 `data`：`true`

---

### 2.5 更新个人信息 `POST /api/user/update/my` ✅

**需登录**。只能改自己 —— 用户 id 从令牌取，**请求体传 `id` 无效**（DTO 里根本没有这个字段）。

请求体 —— `UserUpdateMyDTO`：

```java
@Data
public class UserUpdateMyDTO implements Serializable {
    /**
     * 三个字段全部可选：
     *   null = 不修改
     *   ""   = 清空
     * 前端个人中心三个都会传。
     *
     * ⚠️ 刻意不声明 id 和 userRole ——
     *    一旦加上，配合 BeanUtils 全量拷贝，普通用户就能给自己提权。
     */
    @Size(max = 32, message = "昵称长度不能超过 32")
    private String userName;

    @Size(max = 512, message = "头像地址长度不能超过 512")
    private String userAvatar;

    @Size(max = 512, message = "个人简介长度不能超过 512")
    private String userProfile;
}
```

响应 `data`：`true`

> 前端拿到 `true` 后会再调一次 `get/login` 刷新 store，所以这个 `true` 本身没被直接使用。
>   
> 将来若需要"区分清空与不改"，再引入 `JsonNullable` 或自定义哨兵值。

---

### 2.6 获取当前登录用户 `GET /api/user/get/login` ✅

**需登录**。无参数、无 DTO。页面加载时用它恢复登录态。

响应 `data` —— `UserLoginVO`：

```java
@Data
public class UserLoginVO implements Serializable {
    private Long id;                    // 个人中心展示
    private String userName;            // 右上角昵称
    private String userAvatar;          // 右上角头像
    private String userProfile;         // 个人中心简介
    private String userRole;            // user/admin/ban —— 前端权限判断全靠它
    private LocalDateTime createTime;   // 个人中心"注册时间"
}
```

> 已删除 `updateTime`：全前端搜不到任何使用点。要用时加回来即可。

---

## 3. 题目模块 ✅ 已实现

> 与后端代码一致。特别注意 **请求方法**与 `tags` 的类型（VO 里是数组，完整实体里是 JSON 字符串）。

前缀 `/api/question`

### 3.1 分页查询题目（脱敏）`POST /api/question/list/page/vo` ✅

**公开**，无需登录（已在 SecurityConfig 放行）。

> 用 POST 而不是 GET：查询条件含数组且结构复杂，GET 带 body 是反模式。

请求体 —— `QuestionQueryDTO`：

```java
@Data
public class QuestionQueryDTO extends PageRequest implements Serializable {
    private Long id;            // 可选，前端不传
    private String title;       // 可选，前端传（模糊搜索）
    private List<String> tags;  // 可选，前端传（标签过滤）
}
```

> 早期版本这里还有 `answer`、`content` 两个字段 —— 拿答案和题面内容做过滤没有意义，已删除。

响应 `data`：`Page<QuestionVO>`

```java
@Data
public class QuestionVO implements Serializable {
    private Long id;
    private String title;
    private String content;          // 做题页题面（Markdown）
    private List<String> tags;       // 数组，不是 JSON 字符串
    private Integer submitNum;       // 通过率分母
    private Integer acceptedNum;     // 通过率分子
    private JudgeConfig judgeConfig; // 做题页顶部显示的时间/内存限制（对象，不是 JSON 字符串）
    private LocalDateTime createTime;
}
```

> `judgeConfig` 在 VO 里是**对象**，在完整实体里是**JSON 字符串** —— 这是两者最容易搞混的地方。

> **不含 `answer` 与 `judgeCase`** —— 敏感字段，只有作者本人或管理员通过 `GET /get` 才能拿到。
>   
> 裁剪掉的字段见 [§7.3](#73-预留字段暂不返回)。

### 3.2 查询题目详情（脱敏）`GET /api/question/get/vo?id=1` ✅

**公开**。做题页用这个。**无 DTO**（只有一个 query 参数 `id`）。

响应 `data`：`QuestionVO`（同 3.1，含完整 `content` 和公开的 `samples` 示例）

> **题解怎么看？** VO 里刻意不含 `answer`（防止做题的人偷看）。
> 作者本人和管理员要看题解，请额外请求 3.4 的 `GET /api/question/get` ——
> 前端做题页的"答案" tab 就是这么做的：**不在前端判断权限，直接请求后端**，
> 是作者/管理员就返回 200 + 答案，否则后端返回 40101 / 40400。

### 3.3 分页查询题目（含答案）`POST /api/question/list/page` ✅

**需管理员**。与 3.1 的区别：返回完整 `Question` 实体。

请求体 —— `QuestionAdminQueryDTO`：

```java
@Data
public class QuestionAdminQueryDTO extends PageRequest implements Serializable {
    // 前端管理页目前只传分页字段，暂无额外筛选条件。
    // 以后要按出题人筛选时，在这里加 userId —— 不要往 3.1 的公开 DTO 里加。
}
```

响应 `data`：`Page<Question>`（实体，字段见 3.4）

### 3.4 查询题目完整信息 `GET /api/question/get?id=1` ✅

**需登录**，且**仅作者本人或管理员**，否则 `40101`。**无 DTO**（query 参数 `id`）。

响应 `data`：`Question` 实体 —— **与数据库表一一对应，不做裁剪**：

```java
@Data
@TableName("question")
public class Question implements Serializable {
    private Long id;
    private String title;
    private String content;
    private String tags;         // JSON 数组字符串，前端需 JSON.parse
    private String answer;       // 题解，敏感字段
    private Integer submitNum;
    private Integer acceptedNum;
    private String judgeCase;    // JSON 数组字符串
    private String judgeConfig;  // JSON 对象字符串
    private Integer thumbNum;
    private Integer favourNum;
    private Long userId;
    private Date createTime;
    private Date updateTime;
}
```

### 3.5 创建题目 `POST /api/question/add` ✅

**需登录**。

请求体 —— `QuestionAddDTO`：

```java
@Data
public class QuestionAddDTO implements Serializable {
    @NotBlank(message = "标题不能为空")
    private String title;

    @NotBlank(message = "内容不能为空")
    private String content;

    private List<String> tags;         // 可选
    private String answer;             // 可选
    private List<JudgeCase> judgeCase; // 可选，见 3.9
    private JudgeConfig judgeConfig;   // 可选，见 3.9
}
```

六个字段前端**全部会传**。`userId`、`submitNum`、`acceptedNum` 由服务端设置，请求体传了无效。

响应 `data`：新题目 id

### 3.6 编辑题目 `POST /api/question/edit` ✅

**需登录**，权限：**作者本人或管理员**。

```java
@Data
public class QuestionEditDTO extends QuestionAddDTO {
    @NotNull(message = "题目 id 不能为空")
    private Long id;
}
```

### 3.7 更新题目（管理员通道）`POST /api/question/update` ✅

**需管理员**，结构同 3.6，但**不校验归属**。

```java
@Data
public class QuestionUpdateDTO extends QuestionAddDTO {
    @NotNull(message = "题目 id 不能为空")
    private Long id;
}
```

> 为什么 3.6 和 3.7 长得一样还要分成两个类？
>   
> 因为**权限校验逻辑不同**，将来字段也可能分化（比如管理员通道允许改 `userId`）。
>   
> 共用一个类的话，改一个类会同时影响两条权限链路。
>
> ⚠️ **前端用的是 `/edit` 而不是 `/update`**。早期代码走 `/update`（仅管理员），
>   
> 会导致普通作者改不了自己创建的题目，已修正。

### 3.8 删除题目 `POST /api/question/delete` ✅

**需登录**，权限：**作者本人或管理员**。

请求体 —— `DeleteRequest`（`/api/user/delete` 也复用它，因为结构就是 `{id}`，无额外风险）：

```java
@Data
public class DeleteRequest implements Serializable {
    @NotNull(message = "id 不能为空")
    private Long id;
}
```


响应 `data`：`true`

### 3.9 示例（样例） ✅

题面下方的"输入样例 / 输出样例"，对应洛谷题面的样例区块。**公开给所有做题的人。**

数据库：`question.samples`（TEXT，JSON 数组字符串）

```java
@Data
public class SampleCase implements Serializable {
    private String input;        // 输入样例
    private String output;       // 输出样例
    private String explanation;  // 样例说明，可空。比如"1 加 2 等于 3"
}
```

- `QuestionVO.samples` 是**解析好的数组**（`List<SampleCase>`），随脱敏视图一起返回
- `Question`（完整实体）里仍是 JSON 字符串，编辑页自行 parse

> ⚠️ **示例和判题用例是两回事，不要混用：**
>
> | | 示例 `SampleCase` | 判题用例 `JudgeCase` |
> |---|---|---|
> | 看的人 | 所有做题的人 | 只有判题程序 |
> | 数量 | 1~3 个 | 可能几十个（含边界数据） |
> | 是否公开 | **公开** | 保密，仅作者/管理员可见 |
> | 作用 | 帮人理解题意 | 真正判定对错 |
>
> 把判题用例当示例公开，边界数据（超大输入、特殊字符）就泄露了，题目也失去区分度。

### 3.10 判题配置

```java
@Data
public class JudgeConfig implements Serializable {
    private Long timeLimit;    // 毫秒，默认 1000
    private Long memoryLimit;  // 字节，前端默认 268435456（256MB）
    private Long stackLimit;   // 判题未使用，仅存储展示，默认 0
}

@Data
public class JudgeCase implements Serializable {
    private String input;
    private String output;
}
```

> ⚠️ **单位**（后端存储的单位）：
> - `timeLimit` —— 毫秒（ms）
> - `memoryLimit` —— **字节**（不是 KB 也不是 MB）
> - `stackLimit` —— 字节
>
> 早期代码默认填 `1000`（约 1KB），判题必定超时，前端已改为 256MB（268435456 字节）。
>
> 前端展示与录入都做了换算（见 `src/utils/format.ts`）：
> - 展示：`268435456` → `256 MB`，`1000` → `1 s`
> - 录入：表单以 **MB** 为单位填写，提交前 `mbToBytes()` 转回字节。
>   不转的话后端会收到 `256` 并当成 256 字节，比 1KB 还小。

---

### 3.11 标签筛选（走关联表，不是 JSON 列） ✅

题目标签存在独立的关联表 `question_tag`。**`question` 表里没有 `tags` 列。**

```sql
CREATE TABLE question_tag (
  id           BIGINT NOT NULL AUTO_INCREMENT,
  question_id  BIGINT NOT NULL,
  tag          VARCHAR(64) NOT NULL,
  create_time  DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
  PRIMARY KEY (id),
  UNIQUE KEY uk_question_tag (question_id, tag),
  KEY idx_tag (tag)          -- ★ 筛选走这个索引
);
```

**为什么不用 JSON 列**：在本机 MySQL 8.0.41 上实测过 ——

| 验证项 | 结果 |
|---|---|
| `JSON_CONTAINS` 语义 | 正确：精确匹配、子串不误伤、支持多标签 AND/OR |
| 多值索引能否建 | 能建（`CAST(JSON_EXTRACT(tags,'$[*]') AS CHAR(64) ARRAY)`） |
| **索引是否被优化器使用** | ❌ 5000 行数据下 `JSON_CONTAINS` / `MEMBER OF` / `JSON_OVERLAPS` **全部全表扫描**，连 `FORCE INDEX` 都不走 |
| 能否统计标签热度 | ❌ JSON 数组做不了 GROUP BY |

所以 JSON 方案的性能天花板是硬的，关联表的 `idx_tag` 才是正解。

> 早期这里还有个 `question.tags` 冗余列（存 JSON 数组）。但它**只写不读** ——
> 筛选和展示都走关联表，于是成了没有任何机制能发现不一致的死数据，已删除。
> 需要连标签返回实体时，由 Service 查出来挂到 `Question.tagList`
> （`@TableField(exist = false)` 非数据库字段）上，前端拿到的是数组。

**匹配方式**：

| `tagMatchMode` | 语义 | 实现 |
|---|---|---|
| `and`（默认） | 同时含全部标签，越筛越窄 | 按题目分组，`HAVING 命中数 = 标签数` |
| `or` | 含任意一个即可 | 去重返回命中的 question_id |

前端 `QuestionQueryRequest` 只需多选标签即可，默认交集（LeetCode 就是这个逻辑）。

### 3.12 标签列表 `GET /api/question/tags` ✅

**公开**。**无 DTO**。供题目筛选的下拉框使用。

响应 `data`：`List<TagVO>`，按使用次数倒序

```java
@Data
public class TagVO implements Serializable {
    private String tag;      // 标签
    private Long count;      // 多少道题用了它
}
```

```json
{ "code": 0, "data": [ {"tag":"简单","count":5}, {"tag":"动态规划","count":4} ], "message": "ok" }
```

> 有了它前端就不用让用户手打标签，从源头避免 `"Java"/"java"/" JAVA "` 的同义词混乱。
> 服务端入库前还会做归一化：去空白、去重、截断到 64 字符、最多 10 个标签。


## 4. 提交与判题 ✅ 已实现（判题沙箱未接入）

### 4.0 判题链路概览

```
POST /api/question/question_submit/do
        |
        +- 落库 status=0（等待中）  -- 事务内
        +- publishEvent(new SubmitCreatedEvent(id))
                    |
                    | AFTER_COMMIT  <- 事务提交后才触发
                    v
        JudgeTaskExecutor.onSubmitted()
                    |
                    | @Async("judgeExecutor")  <- 独立线程池，不阻塞请求线程
                    v
        JudgeService.doJudge(submitId)
                    |
                    +- 取题目 -> 解析 judgeCase / judgeConfig
                    +- (1) 编译：docker run ... javac Main.java
                    |       +- 失败 -> status=3「编译错误」并短路
                    +- (2) 逐用例运行：docker run ... java Main < input
                    |       +- 超时 -> status=3「超时」
                    |       +- 非零退出 -> status=3「运行错误」
                    +- (3) 规范化后比对 expected / actual
                    +- (4) 回写 status + judgeInfo
```

**两个关键设计点**：

1. **为什么绕一圈事件**：提交记录的 INSERT 还在事务里、尚未提交，
   此时异步线程去查会**查不到**。用 AFTER_COMMIT 能保证监听器拿到时数据已落定。
   （别把 `@Transactional` 删掉，删了监听器根本不触发。）
2. **为什么必须异步**：一次判题要起若干容器，耗时几秒到几十秒，
   绝不能卡在提交接口上。接口立即返回 `submitId`，前端去提交记录页看结果。

> ⚠️ **沙箱不可用时也要落库**。早期实现里沙箱一抛异常，
> 异常就冒到异步线程最外层被吞掉，那条提交会**永远停在「等待中」**，
> 用户干等着，日志里也没线索。现在 catch 住并回写成「失败 + 原因」。

### 4.0.0 判题环境要求（部署前必看）

判题依赖 Docker，后端通过 `docker` 命令行调用。**代码跑在哪，Docker 就得在哪可用。**

| 环境 | 要求 |
|---|---|
| Windows | 装 **Docker Desktop for Windows**，并开启对应盘符的 File sharing（Settings → Resources → File sharing） |
| Linux / 服务器 | 装 Docker 引擎，且运行后端的用户要有 `docker` 执行权限 |

> **「共享盘符」不等于「占用该盘空间」**。File sharing 只是允许容器读取那个目录，
> 挂进去的只有几 KB 的源码和用例文件，判完即删。
>
> 真正吃磁盘的是 Docker 的**镜像和容器本体**（三个语言镜像 1GB+），
> 那要在 Docker Desktop → Settings → Resources → **Advanced → Disk image location**
> 里改到空间富余的盘（比如 E 盘）。想彻底不碰 C 盘，这一步不能省。
>
> 判题临时目录的位置可用配置指定：
> ```yaml
> judge:
>   sandbox:
>     work-dir: E:/oj-judge-tmp    # 留空则用系统临时目录（Windows 上在 C 盘）
> ```
> 路径转换由 `mountArg()` 处理（`E://...` → `/e/...`），只需把对应盘符加进 File sharing。

> ⚠️ **WSL2 里装了 Docker ≠ Windows 上能用**。
> Windows 进程看不见 Linux 的 `docker` 二进制；更关键的是挂载卷跨不了边界 ——
> 沙箱要把临时目录（Windows 上是 `C://Users//...//Temp//oj-xxx`）挂进容器，
> WSL2 里的 daemon 不认 `C://` 这种路径。
> 代码里做了路径转换（`C://Users//...` → `/c/Users/...`），Docker Desktop 能正常处理。

**首次判题会拉镜像，务必先手动拉一次**：

```bash
docker pull eclipse-temurin:21-jdk   # Java（注意 tag 要和代码里一致）
docker pull gcc:13                   # C++
docker pull golang:1.22-alpine       # Go
```

> 不预拉的后果：拉取镜像要几十秒到几分钟，而宿主机侧超时预算只有
> 「时限 + 5 秒缓冲」（`judge.sandbox.timeout-buffer-ms`），
> 首次判题几乎必定被判成**超时**，且看不出真实原因。

**相关配置**（`application.yml`）：

```yaml
judge:
  sandbox:
    timeout-buffer-ms: 5000        # 题目时限之外的宽限
    max-time-per-case-ms: 10000    # 单用例硬上限
    max-memory-mb: 256             # 容器内存硬上限
```

### 4.0.1 判题状态流转

| 值 | 含义 |
|---|---|
| 0 | 等待中 |
| 1 | 判题中 |
| 2 | 成功（全部用例通过） |
| 3 | 失败（编译错误 / 超时 / 运行错误 / 内存超限 / 沙箱异常） |



> 提交与提交记录查询已实现。**判题需要独立的代码沙箱服务（不在本仓库）**，
>   
> 目前提交后只落库，状态停在 `0 等待中`，需要沙箱回写结果。

### 4.1 提交代码 `POST /api/question/question_submit/do` ✅

**需登录**。

请求体 —— `QuestionSubmitAddDTO`：

```java
@Data
public class QuestionSubmitAddDTO implements Serializable {
    @NotNull(message = "题目 id 不能为空")
    private Long questionId;

    @NotBlank(message = "编程语言不能为空")
    private String language;   // java / cpp / go

    @NotBlank(message = "代码不能为空")
    private String code;
}
```

三个字段前端**全部会传**。响应 `data`：提交记录 id。

> ⚠️ **返回成功只代表"记录已创建"，不代表判题完成。**
>   
> 判题是异步的（写库 → 发消息 → 沙箱执行 → 回写结果），前端要轮询 4.2。

### 4.2 分页查询提交记录 `POST /api/question/question_submit/list/page` ✅

**需登录**。这是**唯一**的查询提交记录接口（没有"按 id 查单条"）。

请求体 —— `QuestionSubmitQueryDTO`：

```java
@Data
public class QuestionSubmitQueryDTO extends PageRequest implements Serializable {
    private Long questionId;   // 可选，前端传（题号搜索框）
    private String language;   // 可选，前端传（语言下拉框）
    // 前端还会额外传 sortField=createTime、sortOrder=descend（来自 PageRequest 基类）
}
```

> `status`、`userId` 前端没用到，暂不声明。要加时在这里加，不要动其它 DTO。

响应 `data`：`Page<QuestionSubmitVO>`

```java
@Data
public class QuestionSubmitVO implements Serializable {
    private Long id;
    private Long questionId;
    private Long userId;
    private String language;
    private Integer status;       // 0 等待中 / 1 判题中 / 2 成功 / 3 失败
    private JudgeInfo judgeInfo;  // 见 4.3
    private String code;          // 仅本人或管理员可见，否则为 null
    private LocalDateTime createTime;
}
```

> `code` 前端列表暂不展示，但接口**必须返回**（它体现了"代码只对本人和管理员可见"的权限语义），
>   
> 将来做"查看提交的代码"时直接可用。

### 4.3 判题结论 `JudgeInfo`

```java
@Data
public class JudgeInfo implements Serializable {
    private String message;   // 判题结论，见下表
    private Long time;        // 运行耗时（毫秒）
}
```

> ⚠️ `message` **中英文混杂**，不要按英文枚举匹配。
>   
> 最稳的判断：`message === "Accepted"` 即通过，其余全部视为未通过。
>   
> 前端已封装 `isAccepted(judgeInfo)`。
>   
> `memory` 因沙箱未接入而恒为 `null`。

| 取值                                         | 含义   |
| ------------------------------------------ | ---- |
| `Accepted`                                 | 通过   |
| `Wrong Answer`                             | 答案错误 |
| `编译错误`                                     | 编译错误 |
| `超时`                                       | 时间超限 |
| `内存溢出`                                     | 内存超限 |
| `输出溢出` / `展示错误` / `运行错误` / `危险操作` / `系统错误` | 各类失败 |

---

## 5. 管理员模块 ✅ 已实现

> 前缀 `/api/user`。权限用**方法级 `@PreAuthorize("hasAuthority('ROLE_admin')")`** 声明在
> Controller 方法上 —— 声明跟着方法走，改 URL 不会让权限静默失效。

**三条安全红线**（缺一不可）：

| # | 规则 | 后果 |
|---|---|---|
| 1 | 不能改**自己**的角色 | 手滑把自己降权，后台就再也进不去了 |
| 2 | 角色值白名单，只允许 `user`/`admin`/`ban` | 传 `superadmin` 会被拒（40000） |
| 3 | 不能封禁/删除**最后一个**管理员 | 系统无人可管 |

> ⚠️ **实现时发现的一个坑**：`@PreAuthorize` 权限不足时抛的是 `AccessDeniedException`，
> 它是 RuntimeException，会被全局异常处理的兜底分支吞成"系统内部异常 50000"。
> 已在 `GlobalExceptionHandler` 里单独处理，返回 **HTTP 403 + code 40101**。
> 原因：方法级异常发生在 DispatcherServlet 内部，Spring Security 的
> `AccessDeniedHandler` 在它外层，管不到。

**关于"删除用户"**：接口保留，但**真实项目应优先用封禁**（`ban`）。
真删会留下孤儿数据（他发的题、提交记录）。前端页面只暴露了封禁/解封，没放删除按钮。

**封禁 / 解封**（5.6 / 5.7）：

| 方法 | 路径 | 请求体 | 说明 |
|---|---|---|---|
| POST | `/api/user/ban` | `DeleteRequest`（`{id}`） | 角色置为 `ban`，登录被拒 |
| POST | `/api/user/unban` | `DeleteRequest`（`{id}`） | 角色恢复为 `user` |

> 更新类接口同样遵循[开头约定](#更新类接口的字段约定务必遵守)：`null` = 不修改。

### 5.1 创建用户 `POST /api/user/add` ✅

```java
@Data
public class UserAddDTO implements Serializable {
    private String userName;
    private String userAccount;
    private String userAvatar;
    private String userRole;    // 仅管理员可指定
}
```

响应 `data`：新用户 id

### 5.2 删除用户 `POST /api/user/delete` ✅

请求体：`DeleteRequest`（见 3.8，复用）。响应 `data`：`true`

### 5.3 更新用户 `POST /api/user/update` ✅

```java
@Data
public class UserUpdateDTO implements Serializable {
    @NotNull(message = "id 不能为空")
    private Long id;

    private String userName;
    private String userAvatar;
    private String userProfile;
    private String userRole;    // 仅管理员可改
}
```

> 注意它和 2.5 的 `UserUpdateMyDTO` 的区别：这个**有 `id` 和 `userRole`**，
>   
> 因为它是管理员改别人。两个类绝不合并。

响应 `data`：`true`

### 5.4 按 id 获取用户 `GET /api/user/get?id=1` ✅

**无 DTO**（query 参数 `id`）。响应 `data`：`User` 实体（**含密码哈希，仅限管理员**）

### 5.5 分页获取用户列表 `POST /api/user/list/page` ✅

```java
@Data
public class UserQueryDTO extends PageRequest implements Serializable {
    private Long id;
    private String userName;
    private String userProfile;
    private String userRole;
}
```

响应 `data`：`Page<UserVO>`

```java
@Data
public class UserVO implements Serializable {
    private Long id;
    private String userName;
    private String userAvatar;
    private String userProfile;
    private String userRole;
    private LocalDateTime createTime;
}
```

---

## 6. 接口总览

| #  | 方法   | 路径                                        | 请求 DTO                   | 响应 data                  | 登录 | 权限       | 状态 |
| -- | ---- | ----------------------------------------- | ------------------------ | ------------------------ | -- | -------- | -- |
| 1  | POST | `/api/user/register`                      | `UserRegisterDTO`        | `Long`                   | —  | —        | ✅  |
| 2  | POST | `/api/user/login`                         | `UserLoginDTO`           | `LoginResponseVO`        | —  | —        | ✅  |
| 3  | POST | `/api/user/refresh`                       | —（靠 Cookie）              | `TokenResponseVO`        | —  | —        | ✅  |
| 4  | POST | `/api/user/logout`                        | —                        | `Boolean`                | ✅  | 本人       | ✅  |
| 5  | POST | `/api/user/update/my`                     | `UserUpdateMyDTO`        | `Boolean`                | ✅  | 本人       | ✅  |
| 6  | GET  | `/api/user/get/login`                     | —                        | `UserLoginVO`            | ✅  | 本人       | ✅  |
| 7  | POST | `/api/question/list/page/vo`              | `QuestionQueryDTO`       | `Page<QuestionVO>`       | —  | —        | ✅  |
| 8  | GET  | `/api/question/get/vo`                    | —（`id`）                  | `QuestionVO`             | —  | —        | ✅  |
| 9  | POST | `/api/question/list/page`                 | `QuestionAdminQueryDTO`  | `Page<Question>`         | ✅  | admin    | ✅  |
| 10 | GET  | `/api/question/get`                       | —（`id`）                  | `Question`               | ✅  | 作者/admin | ✅  |
| 11 | POST | `/api/question/add`                       | `QuestionAddDTO`         | `Long`                   | ✅  | —        | ✅  |
| 12 | POST | `/api/question/edit`                      | `QuestionEditDTO`        | `Boolean`                | ✅  | 作者/admin | ✅  |
| 13 | POST | `/api/question/update`                    | `QuestionUpdateDTO`      | `Boolean`                | ✅  | admin    | ✅  |
| 14 | POST | `/api/question/delete`                    | `DeleteRequest`          | `Boolean`                | ✅  | 作者/admin | ✅  |
| 15 | POST | `/api/question/question_submit/do`        | `QuestionSubmitAddDTO`   | `Long`                   | ✅  | —        | ✅  |
| 16 | POST | `/api/question/question_submit/list/page` | `QuestionSubmitQueryDTO` | `Page<QuestionSubmitVO>` | ✅  | —        | ✅  |
| 17 | POST | `/api/user/add`                           | `UserAddDTO`             | `Long`                   | ✅  | admin    | ✅ |
| 18 | POST | `/api/user/delete`                        | `DeleteRequest`          | `Boolean`                | ✅  | admin    | ✅ |
| 19 | POST | `/api/user/update`                        | `UserUpdateDTO`          | `Boolean`                | ✅  | admin    | ✅ |
| 20 | GET  | `/api/user/get`                           | —（`id`）                  | `UserVO`                   | ✅  | admin    | ✅ |
| 21 | POST | `/api/user/list/page`                     | `UserQueryDTO`           | `Page<UserVO>`           | ✅  | admin    | ✅ |
| 22 | POST | `/api/user/ban` | `DeleteRequest` | `Boolean` | ✅ | admin | ✅ |
| 23 | POST | `/api/user/unban` | `DeleteRequest` | `Boolean` | ✅ | admin | ✅ |

---

## 7. DTO / VO 设计约定

### 7.1 三条规则

| 规则                | 说明                                          |
| ----------------- | ------------------------------------------- |
| **一个接口一个 DTO**    | 共用字段靠继承（`extends PageRequest`）复用，权限边界靠拆分类隔开 |
| **VO 只留消费方用到的字段** | 没用到的不写；加字段永远比删字段容易                          |
| **实体不裁剪**         | 返回数据库实体的接口字段与表一一对应，脱敏靠 VO 而不是改实体            |

**为什么不用一个大 DTO**：DTO 的字段清单就是攻击面。
  
把 `update/my` 和 `update` 合并后，普通用户就能在改自己资料时塞 `userRole: "admin"` 提权；
  
`isDelete` 会让客户端绕过逻辑删除。历史教训：`generated/` 里那份
  
`QuestionQueryRequest` 混进了 `answer`、`content`、`userId`，导致前端生成的类型全是废字段。

### 7.2 类清单索引

| 类                                               | 类型   | 用于              | 状态 |
| ----------------------------------------------- | ---- | --------------- | -- |
| `BaseResponse`                                  | 响应包装 | 所有接口            | ✅  |
| `PageRequest`                                   | 分页基类 | 所有分页 DTO 的父类    | ✅  |
| `UserRegisterDTO`                               | 请求   | 2.1             | ✅  |
| `UserLoginDTO`                                  | 请求   | 2.2             | ✅  |
| `LoginResponseVO`                               | 响应   | 2.2             | ✅  |
| `TokenResponseVO`                               | 响应   | 2.3             | ✅  |
| `UserUpdateMyDTO`                               | 请求   | 2.5             | ✅  |
| `UserLoginVO`                                   | 响应   | 2.2 / 2.6       | ✅  |
| `QuestionQueryDTO`                              | 请求   | 3.1             | ✅  |
| `QuestionAdminQueryDTO`                         | 请求   | 3.3             | ✅  |
| `QuestionVO`                                    | 响应   | 3.1 / 3.2       | ✅  |
| `Question`（实体）                                  | 响应   | 3.3 / 3.4       | ✅  |
| `QuestionAddDTO`                                | 请求   | 3.5             | ✅  |
| `QuestionEditDTO`                               | 请求   | 3.6             | ✅  |
| `QuestionUpdateDTO`                             | 请求   | 3.7             | ✅  |
| `DeleteRequest`                                 | 请求   | 3.8 / 5.2       | ✅  |
| `JudgeConfig` / `JudgeCase`                     | 内嵌   | 3.5 / 3.6 / 3.7 | ✅  |
| `SampleCase`                                    | 内嵌   | 3.9             | ✅  |
| `CodeSandbox`                                   | 抽象   | 4.0             | ✅  |
| `ExecuteRequest` / `ExecuteResult`              | 内嵌   | 4.0             | ✅  |
| `JudgeStatus`                                   | 内嵌   | 4.0             | ✅  |
| `QuestionSubmitAddDTO`                          | 请求   | 4.1             | ✅  |
| `QuestionSubmitQueryDTO`                        | 请求   | 4.2             | ✅  |
| `QuestionSubmitVO`                              | 响应   | 4.2             | ✅  |
| `JudgeInfo`                                     | 内嵌   | 4.2             | ✅  |
| `UserAddDTO` / `UserUpdateDTO` / `UserQueryDTO` | 请求   | 5.1 / 5.3 / 5.5 | ✅  |
| `UserVO`                                        | 响应   | 5.5             | ✅  |

### 7.3 预留字段（暂不返回）

这些字段**被有意裁剪掉了**，登记在此便于将来按需加回：

| 所属                       | 字段                       | 裁剪原因          | 什么时候加回来       |
| ------------------------ | ------------------------ | ------------- | ------------- |
| `UserLoginVO`            | `updateTime`             | 全前端无使用点       | 需要展示"最后活跃时间"时 |
| `QuestionVO`             | `userId` / `userVO`      | 列表页暂时不显示出题人   | 要做"谁出的题"时     |
| `QuestionVO`             | `thumbNum` / `favourNum` | 点赞收藏功能未做      | 做互动功能时        |
| `QuestionVO`             | `updateTime`             | 前端未使用         | 需要时           |
| `JudgeInfo`              | `memory`                 | 沙箱未实现内存统计     | 沙箱支持后         |
| `QuestionQueryDTO`       | `answer` / `content`     | 拿答案/题面做过滤没有意义 | 不需要           |
| `question` 表             | `tags` 列                 | **已删除** —— 只写不读的死数据，标签唯一来源是 `question_tag` | 不需要 |
| `QuestionSubmitQueryDTO` | `status` / `userId`      | 前端暂无这些筛选项     | 加筛选条件时        |

> `QuestionSubmitVO.code` **已保留**：它体现"代码仅本人/管理员可见"的权限语义，
>   
> 虽当前列表不显示，但将来做"查看提交的代码"时直接可用。

---

## 附录 A：联调用测试数据

题目模块经过一轮全量功能测试（63 项断言全部通过），**测试数据已保留在库中**，可直接用来联调前端：

| 账号 | 密码 | 角色 | 用途 |
|---|---|---|---|
| `admin` | `Admin123456` | **admin** | 出题人 + 管理员，能进 `/admin/user`、管理题目、看完整实体 |
| `alice` | `User123456` | user | 普通用户，用来验证"非作者/非管理员被拒" |
| `bob001` | `User123456` | user | 第二个普通用户，用来验证提交记录的 code 可见性 |

（库里原有的 `xmkd` / `aaaa` 两个账号未动。）

**数据规模**：12 道题（id 41–52，其中 53 是测试删除逻辑留下的 `is_delete=1` 记录）、
32 条标签关联、12 条提交记录、17 个不同标签。

题目覆盖 A+B、两数之和、反转链表、有效的括号、二叉树中序遍历、爬楼梯、最长回文子串、
合并区间、快速排序、0-1 背包、Dijkstra 最短路、编辑距离；通过率从 28% 到 90% 不等
（难题低、简单题高），列表页的通过率一列有真实数值可看。

> `submit_num` / `accepted_num` 是**直接改库**造的 —— 判题沙箱没接入，`accepted_num` 不会自增。
> 如果要重置这批数据：
> `DELETE FROM question_submit; DELETE FROM question_tag; DELETE FROM question;`

## 附录 B：题目模块遗留问题

题目模块已实现并通过冒烟测试（28 项断言全过）。以下两项历史遗留，建议抽空处理：

| 文件                                                     | 问题                                               |
| ------------------------------------------------------ | ------------------------------------------------ |
| `QuesionMapper.java`                                   | 文件名拼错（`Quesion` 少个 `t`）。重命名不影响功能，但每次 import 都很扎眼 |
| `question` 表                                           | `create_time` 是 `datetime`（精度到秒）。同一秒创建的记录排序值相同，  |
| 已在 `SortUtils` 里用 id 做二级排序兜底；若要根治可改成 `datetime(3)` 存毫秒 |                                                  |

> 已修复的：`SORT_ORDER_DESC` 的前导空格、Controller 的 `@GetMapping` + `@RequestBody`、
>   
> `QuestionVO` 空类、`QuestionServiceImpl` 缺 `@Service` 和空方法体。

## 附录 C：数据模型与建表脚本

**建表脚本：`sql/oj_schema.sql`**

从零搭建数据库：

```bash
mysql -u root -p -e "CREATE DATABASE IF NOT EXISTS oj DEFAULT CHARSET utf8mb4;"
mysql -u root -p oj < sql/oj_schema.sql
```

脚本特点（已实测验证）：

- 全部用 `CREATE TABLE IF NOT EXISTS`，**可重复执行不会丢数据**
- 不含任何 `DROP` 语句，避免误删
- 除业务表外，还写了注释说明为什么 `tags` 要用关联表、为什么角色要白名单
- 末尾附了"如何把账号提升为管理员"的说明（新库没有管理员时进不了用户管理页）

> 改表结构后请同步更新这个文件 —— 它是数据库结构的唯一权威来源，
> 别再像之前那样只在命令行里执行一遍就完事。

**user 表**

`id, user_account, user_name, user_avatar, user_password(BCrypt哈希), user_profile, user_role, create_time, update_time, is_delete`

> ⚠️ 实体字段必须与列严格对应，每个字段都显式加了 `@TableField("真实列名")`。
>   
> 曾因 `username` 对不上 `user_name` 导致登录必失败，详见教程第 9 章。

**question 表**

`id, title, content, answer, submit_num, accepted_num, judge_case(JSON), judge_config(JSON), thumb_num, favour_num, user_id, create_time, update_time, is_delete`

> **没有 `tags` 列** —— 标签在 `question_tag` 关联表；实体上的 `tagList` 是非数据库字段
> （`@TableField(exist = false)`），由 Service 查询后填充

**question_submit 表**（尚未建）

`id, language, code, judge_info(JSON), status, question_id, user_id, create_time, update_time, is_delete`

## 附录 D：术语

| 术语          | 含义                                 |
| ----------- | ---------------------------------- |
| **DTO**     | 请求体对象，一个接口一个，字段清单即攻击面              |
| **VO**      | 脱敏响应对象，只留消费方用到的字段                  |
| **实体**      | 数据库原始记录，含敏感字段，只对本人/管理员开放           |
| **AT / RT** | Access Token / Refresh Token，见 1.4 |
| **轮换**      | 每次刷新都换一张新 RT，旧 RT 立即作废             |
| **重放检测**    | RT 被第二次使用时判定为泄露，吊销该用户全部设备          |
