<template>
  <div id="submitDetailView" class="page-shell">
    <div class="detail-head">
      <a-button type="text" @click="goBack">
        <template #icon><IconLeft /></template>
        返回提交记录
      </a-button>
    </div>

    <a-spin :loading="loading" style="width: 100%">
      <template v-if="submit">
        <h2 class="page-title">
          提交 #{{ submit.id }}
          <a-tag :color="resultColor" size="medium" class="verdict-tag">
            {{ verdictText }}
          </a-tag>
        </h2>

        <!-- ------------------------------------------------ 判题概况 -->
        <div class="page-card">
          <a-descriptions :column="{ xs: 1, md: 2, lg: 3 }" size="medium">
            <a-descriptions-item label="题目">
              <!-- 题目可点，直接跳去做这道题；题目被删了就退化成纯文本 -->
              <a-link v-if="submit.questionId" @click="toQuestionPage">
                {{ submit.questionTitle || `题目 #${submit.questionId}` }}
              </a-link>
              <span v-else class="muted">题目已删除</span>
            </a-descriptions-item>
            <a-descriptions-item label="语言">
              <a-tag :color="languageColor" size="small">
                {{ languageLabel }}
              </a-tag>
            </a-descriptions-item>
            <a-descriptions-item label="提交时间">
              {{ formatDate(submit.createTime) }}
            </a-descriptions-item>
            <a-descriptions-item label="耗时">
              <span v-if="submit.judgeInfo?.time != null">
                {{ formatTime(submit.judgeInfo.time) }}
              </span>
              <span v-else class="muted">—</span>
            </a-descriptions-item>
            <a-descriptions-item label="内存">
              <span v-if="submit.judgeInfo?.memory != null">
                {{ formatMemory(submit.judgeInfo.memory) }}
              </span>
              <span v-else class="muted">—</span>
            </a-descriptions-item>
            <a-descriptions-item label="提交者">
              <span v-if="submit.userAccount">{{ submit.userAccount }}</span>
              <span v-else class="muted">用户 #{{ submit.userId }}</span>
            </a-descriptions-item>
          </a-descriptions>
        </div>

        <!-- ------------------------------------------------ 报错信息 -->
        <!--
          只在真的有报错时整块出现。判对了就不占地方，
          因为 Accepted 之后这块永远为空。
        -->
        <div v-if="submit.judgeInfo?.errorMessage" class="page-card error-card">
          <div class="card-title">判题详情</div>
          <pre class="error-detail">{{ submit.judgeInfo.errorMessage }}</pre>
          <div class="error-tip">{{ errorTip }}</div>
        </div>

        <!-- ------------------------------------------------ 源代码 -->
        <div class="page-card">
          <div class="code-head">
            <span class="card-title">源代码</span>
            <a-space>
              <a-tag :color="languageColor" size="small">{{ languageLabel }}</a-tag>
              <a-button size="mini" type="text" @click="copyCode">
                <template #icon><IconCopy /></template>
                {{ copied ? "已复制" : "复制" }}
              </a-button>
            </a-space>
          </div>

          <!--
            代码为空有两种可能，要分开提示：
              1) 是别人的提交，后端按权限把 code 置空了
              2) 数据异常/题目被删
            不区分的话会让人以为"代码丢了"。
          -->
          <a-empty v-if="!submit.code" :description="emptyCodeTip" />
          <div v-else class="code-wrap">
            <CodeEditor
              :value="submit.code"
              :language="editorLanguage"
              :readonly="true"
              :handle-change="() => {}"
            />
          </div>
        </div>
      </template>

      <a-result v-else-if="!loading && loadError" status="warning" :title="loadError">
        <template #extra>
          <a-button type="primary" @click="goBack">返回提交记录</a-button>
        </template>
      </a-result>
    </a-spin>
  </div>
</template>

<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useRoute, useRouter } from "vue-router";
import message from "@arco-design/web-vue/es/message";
import { IconLeft, IconCopy } from "@arco-design/web-vue/es/icon";
import * as questionApi from "@/api/question";
import { QuestionSubmitVO } from "@/api/question";
import { formatDate } from "@/utils/date";
import { formatMemory, formatTime } from "@/utils/format";
import CodeEditor from "@/components/CodeEditor.vue";

/**
 * 提交详情页。
 *
 * <p>为什么单独一页而不是弹窗：源码通常有几十上百行，弹窗里看代码要来回滚动，
 * 而且没法把 URL 分享/收藏到某一次提交。独立路由（/submit/:id）两件事都解决了。
 */

const route = useRoute();
const router = useRouter();

const submit = ref<QuestionSubmitVO | null>(null);
const loading = ref(true);
const loadError = ref("");
const copied = ref(false);

const submitId = computed(() => Number(route.params.id));

const load = async () => {
  const id = submitId.value;
  if (!Number.isFinite(id) || id <= 0) {
    loading.value = false;
    loadError.value = "提交号不合法";
    return;
  }
  loading.value = true;
  loadError.value = "";
  try {
    submit.value = await questionApi.getQuestionSubmitById(id);
  } catch (error: any) {
    // 后端的三种情况：40101 无权限 / 40400 不存在 / 其他
    loadError.value = error?.message ?? "加载失败";
    submit.value = null;
  } finally {
    loading.value = false;
  }
};

// 立即执行一次；同时支持在页面内直接改 URL 参数（比如从列表连点不同的记录）
watch(submitId, load, { immediate: true });

// ---------------------------------------------------------------- 展示映射

/**
 * 结论文案。
 *
 * <p>判完了用 judgeInfo.message（"通过" / "答案错误" / "超时"……），
 * 没判完退回 status（等待中 / 判题中）。
 */
const verdictText = computed(() => {
  const s = submit.value;
  if (!s) return "";
  if (s.judgeInfo?.message) return s.judgeInfo.message;
  if (s.status === 0) return "等待中";
  if (s.status === 1) return "判题中";
  return "—";
});

/**
 * 结论颜色。
 *
 * <p>通过与否看数字 status（2 = 通过），不比对文案 ——
 * message 是会改的展示文字，拿它做判断等于把逻辑绑在文案上。
 *
 * <p>「判题服务异常」单独给橙色：那是平台的问题，不该和"用户写错代码"同色。
 */
const resultColor = computed(() => {
  const s = submit.value;
  if (!s) return "gray";
  if (s.status === 2) return "green";
  if (questionApi.isSystemError(s.judgeInfo?.message)) return "orange";
  if (s.status === 3) return "red";
  if (s.status === 1) return "arcoblue";
  return "gray";
});

const languageLabels: Record<string, { label: string; color: string; monaco: string }> = {
  java: { label: "Java", color: "orange", monaco: "java" },
  cpp: { label: "C++", color: "blue", monaco: "cpp" },
  go: { label: "Go", color: "cyan", monaco: "go" },
  python: { label: "Python", color: "green", monaco: "python" },
};

const languageLabel = computed(
  () => languageLabels[submit.value?.language ?? ""]?.label ?? submit.value?.language ?? "—"
);
const languageColor = computed(
  () => languageLabels[submit.value?.language ?? ""]?.color ?? "gray"
);
/** 交给 monaco 的高亮语言标识 */
const editorLanguage = computed(
  () => languageLabels[submit.value?.language ?? ""]?.monaco ?? "plaintext"
);

/**
 * 按结论给一句"下一步该干什么"。
 *
 * <p>只说"编译错误"等于什么都没说 —— 用户看到的首屏信息应该是
 * "这是你代码的问题，去看上面的报错"还是"这是我的问题，重新提交"。
 */
const errorTip = computed(() => {
  switch (submit.value?.judgeInfo?.message) {
    case "编译错误":
      return "编译没通过。常见原因：Java 类名必须是 Main、缺少 import、语法错误。上面是编译器原文。";
    case "答案错误":
      return "程序能跑，但输出和预期不一致。检查分隔符、大小写、行末多余空格（判题会忽略行尾空白和末尾空行）。";
    case "超时":
      return "超过了题目时限。看看有没有死循环，或者算法复杂度能不能再降一档。";
    case "内存超限":
      return "超过了题目内存上限。注意别一次性把所有结果都存进列表。";
    case "运行错误":
      return "程序非正常退出。常见原因：数组越界、空指针、除零、栈溢出。";
    case "代码包含危险操作":
      return "代码里出现了被禁止的 API（如 Runtime.getRuntime、ProcessBuilder）。这是平台的安全限制。";
    case "判题服务异常":
      return "这不是你代码的问题，是判题环境出了问题。重新提交一次通常就好。";
    default:
      return "";
  }
});

/**
 * 代码为空时的说明。
 *
 * <p>两种情况要分开讲，否则用户会以为"我的代码丢了"。
 */
const emptyCodeTip = computed(() => {
  const s = submit.value;
  if (!s) return "没有代码";
  // 后端只在「非本人且非管理员」时把 code 置空
  return "看不到这条提交的代码 —— 只有提交者本人和管理员可以查看源码。";
});

// ---------------------------------------------------------------- 动作

const goBack = () => {
  router.push({ path: "/question_submit" });
};

const toQuestionPage = () => {
  if (submit.value?.questionId) {
    router.push({ path: `/view/question/${submit.value.questionId}` });
  }
};

const copyCode = async () => {
  const code = submit.value?.code;
  if (!code) return;
  try {
    await navigator.clipboard.writeText(code);
    copied.value = true;
    message.success("已复制到剪贴板");
    // 2 秒后恢复文案，避免一直显示"已复制"
    window.setTimeout(() => (copied.value = false), 2000);
  } catch {
    message.error("复制失败，请手动选中代码复制");
  }
};
</script>

<style scoped>
#submitDetailView {
  max-width: 1280px;
  margin: 0 auto;
}

.detail-head {
  margin-bottom: 8px;
}

.verdict-tag {
  margin-left: 10px;
  vertical-align: middle;
}

.muted {
  color: var(--color-text-3, #86909c);
}

.card-title {
  font-weight: 600;
  font-size: 14px;
  margin-bottom: 10px;
}

.error-card {
  /* 左侧一条橙边：一眼看出这是"出事了"的区域，而不是普通信息卡 */
  border-left: 3px solid #ff7d00;
}

.error-detail {
  margin: 0;
  max-height: 320px;
  overflow: auto;
  padding: 10px 12px;
  background: var(--color-fill-2, #f7f8fa);
  border-radius: 4px;
  font-family: Consolas, Monaco, "Courier New", monospace;
  font-size: 12px;
  line-height: 1.6;
  white-space: pre-wrap;
  word-break: break-all;
}

.error-tip {
  margin-top: 10px;
  font-size: 12px;
  line-height: 1.6;
  color: var(--color-text-2, #4e5969);
}

.code-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 10px;
}

.code-wrap {
  border-radius: 6px;
  overflow: hidden;
}
</style>
