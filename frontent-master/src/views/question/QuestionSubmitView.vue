<template>
  <div id="questionSubmitView" class="page-shell">
    <h2 class="page-title">提交记录</h2>
    <p class="page-subtitle">判题结果实时刷新，等待中的记录每 2 秒自动查询一次</p>
    <div class="page-card">
      <div class="filter-bar">
        <a-input-number
          v-model="searchParams.questionId"
          placeholder="题号"
          hide-button
          allow-clear
          :style="{ width: '140px' }"
        />
        <a-select
          v-model="searchParams.language"
          :options="['java', 'cpp', 'go', 'python']"
          placeholder="编程语言"
          allow-clear
          :style="{ width: '160px' }"
        />
        <a-button type="primary" @click="doSubmit">搜索</a-button>
      </div>
      <!-- 后端对普通用户强制只返回自己的提交，这里如实告知，避免用户以为"别人的记录去哪了" -->
      <a-alert v-if="!isAdmin" type="normal" style="margin-bottom: 12px">
        这里只显示你自己的提交记录
      </a-alert>
      <a-table
        ref="tableRef"
        :columns="columns"
        :data="dataList"
        :pagination="{
          showTotal: true,
          pageSize: searchParams.pageSize,
          current: searchParams.current,
          total,
        }"
        @page-change="onPageChange"
      >
      <!--
        题目列：显示标题而不是 id。
        只给 id 的话用户认不出是哪道题，得点进去才知道；标题本身可点，直达做题页。
        题目被删除时退化成 "题目 #id"，不让整行显示空白。
      -->
      <template #question="{ record }">
        <a-link v-if="record.questionId" @click="toQuestionPage(record)">
          {{ record.questionTitle || `题目 #${record.questionId}` }}
        </a-link>
        <span v-else class="muted">已删除</span>
      </template>
      <!-- 结论列：判完了就是 Accepted / 编译错误 / 超时……，没判完就显示"等待中/判题中" -->
      <template #status="{ record }">
        <a-space direction="vertical" size="mini">
          <a-tag :color="resultColor(record.judgeInfo?.message, record.status)">
            {{ record.judgeInfo?.message ?? formatSubmitStatus(record.status) }}
          </a-tag>
          <!--
            报错详情跟着结论走。只给"编译错误"四个字等于什么都没说，
            最常见的其实是类名不是 Main，javac 的原文里写得清清楚楚。
          -->
          <a-popover
            v-if="record.judgeInfo?.errorMessage"
            :content-style="{ maxWidth: '480px' }"
          >
            <a-link size="mini">查看错误详情</a-link>
            <template #content>
              <pre class="error-detail">{{ record.judgeInfo.errorMessage }}</pre>
            </template>
          </a-popover>
        </a-space>
      </template>
      <!-- 指标列：只放耗时和内存。结论和报错都在左边那列 -->
      <template #judgeInfo="{ record }">
        <a-space direction="vertical" size="mini">
          <span v-if="record.judgeInfo?.time != null" class="judge-meta">
            耗时 {{ formatTime(record.judgeInfo.time) }}
          </span>
          <span v-if="record.judgeInfo?.memory != null" class="judge-meta">
            内存 {{ formatMemory(record.judgeInfo.memory) }}
          </span>
          <span
            v-if="
              record.judgeInfo?.time == null && record.judgeInfo?.memory == null
            "
            class="judge-meta"
          >
            —
          </span>
        </a-space>
      </template>
      <template #createTime="{ record }">
        {{ formatDate(record.createTime) }}
      </template>
      <!--
        操作列：进详情页看源码。
        列表不返回代码（一页 10 条代码几十 KB 且列表用不到），
        所以"看代码"必须是一次主动跳转。
      -->
      <template #action="{ record }">
        <a-link @click="toSubmitDetail(record)">查看详情</a-link>
      </template>
    </a-table>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, onUnmounted, ref, watchEffect } from "vue";
import * as questionApi from "@/api/question";
import {
  formatSubmitStatus,
  QuestionSubmitQueryRequest,
  QuestionSubmitVO,
} from "@/api/question";
import { formatDate } from "@/utils/date";
import { formatMemory, formatTime } from "@/utils/format";
import message from "@arco-design/web-vue/es/message";
import { useRouter } from "vue-router";
import { useStore } from "vuex";
import ACCESS_ENUM from "@/access/accessEnum";

const store = useStore();

/** 管理员能看全部提交；普通用户的列表已被后端收窄为只看自己 */
const isAdmin = computed(
  () => store.state.user?.loginUser?.userRole === ACCESS_ENUM.ADMIN
);

const tableRef = ref();

const dataList = ref<QuestionSubmitVO[]>([]);
const total = ref(0);
const searchParams = ref<QuestionSubmitQueryRequest>({
  questionId: undefined,
  language: undefined,
  pageSize: 10,
  current: 1,
});

const loadData = async () => {
  try {
    const data = await questionApi.listQuestionSubmitByPage({
      ...searchParams.value,
      sortField: "createTime",
      sortOrder: "descend",
    });
    dataList.value = data.records;
    total.value = data.total;
    startPollingIfNeeded();
  } catch (error: any) {
    message.error("加载失败：" + (error?.message ?? "请稍后重试"));
  }
};

/**
 * watchEffect 会立即执行一次，无需再写 onMounted，否则首屏重复请求两次。
 */
watchEffect(() => {
  loadData();
});

/**
 * 结论标签的颜色 + 文案来源。
 *
 * <p>这一列有两条数据来源，优先级是「结论 > 状态」：
 * <ol>
 *   <li>判完了 —— 用 {@code judgeInfo.message}（Accepted / 编译错误 / 超时……）</li>
 *   <li>还没判完 —— 退回 {@code status}（0 等待中 / 1 判题中）</li>
 * </ol>
 *
 * <p>⚠️ 只认 "Accepted" 才算通过 —— message 是中英文混杂的，
 * 别按英文枚举去匹配。
 *
 * <p>「判题服务异常」单独给橙色：那是我们自己的问题（比如 Docker 没起），
 * 不是用户代码错了，不该和用户写错代码用同一个颜色。
 */
const resultColor = (message?: string, status?: number): string => {
  // 通过与否看数字状态，不比对文案（message 是会改的展示文字）
  if (status === 2) return "green";
  if (message) return message === "判题服务异常" ? "orange" : "red";
  if (status === 1) return "arcoblue";
  if (status === 3) return "red";
  return "gray";
};

/** 还没出结果：等待中 / 判题中 */
const isPending = (record: QuestionSubmitVO) =>
  record.status === 0 || record.status === 1;


/**
 * 有提交还在排队时自动刷新。
 *
 * 为什么用轮询而不是 WebSocket：判题耗时几秒到几十秒，量级上轮询完全够用，
 * 引入长连接反而要处理重连、鉴权、多实例广播一堆事。等真有实时通知需求再换。
 */
const POLL_INTERVAL_MS = 2000;
let pollTimer: number | undefined;

const startPollingIfNeeded = () => {
  if (pollTimer !== undefined) return;
  const hasPending = dataList.value.some(isPending);
  if (!hasPending) return;
  pollTimer = window.setInterval(async () => {
    await loadData();
    // 全部出结果就停，避免离开页面后还在后台刷
    if (!dataList.value.some(isPending)) {
      stopPolling();
    }
  }, POLL_INTERVAL_MS);
};

const stopPolling = () => {
  if (pollTimer !== undefined) {
    window.clearInterval(pollTimer);
    pollTimer = undefined;
  }
};

/**
 * ⚠️ 这行必须放在 stopPolling 声明<b>之后</b>。
 *
 * const 声明存在暂时性死区（TDZ）：在声明之前访问会抛
 * ReferenceError，导致整个 <script setup> 初始化中断、组件渲染不出来
 * （现象就是页面一片空白）。之前误把它写在文件上方，提交记录页直接白屏。
 */
onUnmounted(stopPolling);

const columns = computed(() => {
  const list = [
    {
      title: "提交号",
      dataIndex: "id",
    },
    {
      title: "题目",
      slotName: "question",
    },
    {
      title: "编程语言",
      dataIndex: "language",
    },
    {
      title: "判题状态",
      slotName: "status",
    },
    {
      title: "判题信息",
      slotName: "judgeInfo",
    },
    {
      title: "创建时间",
      slotName: "createTime",
    },
    {
      title: "操作",
      slotName: "action",
    },
  ];
  // 列表已经收窄为只看自己的，这一列对普通用户恒等于自己，没有信息量
  if (isAdmin.value) {
    // 插在「创建时间」之前，保持操作列始终在最右
    list.splice(6, 0, { title: "提交者", dataIndex: "userAccount" });
  }
  return list;
});

const onPageChange = (page: number) => {
  searchParams.value = {
    ...searchParams.value,
    current: page,
  };
};

const router = useRouter();

/**
 * 跳到做题页（点题目标题）。
 *
 * <p>注意入参是**提交记录**而不是题目对象 —— 列表里没有完整 QuestionVO，
 * 但从提交记录上已经能拿到 questionId，够用了。
 */
const toQuestionPage = (record: QuestionSubmitVO) => {
  if (record.questionId) {
    router.push({ path: `/view/question/${record.questionId}` });
  }
};

/**
 * 跳到提交详情页看源码。
 */
const toSubmitDetail = (record: QuestionSubmitVO) => {
  router.push({ path: `/question_submit/${record.id}` });
};

/**
 * 确认搜索，重新加载数据
 */
const doSubmit = () => {
  // 这里需要重置搜索页号
  searchParams.value = {
    ...searchParams.value,
    current: 1,
  };
};
</script>

<style scoped>
#questionSubmitView {
  max-width: 1280px;
  margin: 0 auto;
}

.judge-meta {
  font-size: 12px;
  color: var(--color-text-3, #86909c);
}

.muted {
  color: var(--color-text-3, #86909c);
}

.error-detail {
  margin: 0;
  max-height: 260px;
  overflow: auto;
  padding: 8px 10px;
  background: var(--color-fill-2, #f7f8fa);
  border-radius: 4px;
  font-family: Consolas, Monaco, "Courier New", monospace;
  font-size: 12px;
  line-height: 1.5;
  white-space: pre-wrap;
  word-break: break-all;
}
</style>
