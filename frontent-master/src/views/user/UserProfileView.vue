<template>
  <div id="userProfileView" class="page-shell">
    <h2 class="page-title">个人中心</h2>
    <p class="page-subtitle">维护你的昵称、头像与简介</p>
    <a-card style="max-width: 640px; margin: 0 auto">
      <a-descriptions :column="1" bordered style="margin-bottom: 24px">
        <a-descriptions-item label="用户 ID">
          {{ loginUser.id ?? "-" }}
        </a-descriptions-item>
        <a-descriptions-item label="角色">
          <a-tag :color="roleColor">{{ roleText }}</a-tag>
        </a-descriptions-item>
        <a-descriptions-item label="注册时间">
          {{ formatTime(loginUser.createTime) }}
        </a-descriptions-item>
      </a-descriptions>

      <a-form
        :model="form"
        label-align="left"
        auto-label-width
        @submit-success="handleSubmit"
      >
        <a-form-item field="userName" label="昵称">
          <a-input
            v-model="form.userName"
            placeholder="给自己起个昵称"
            :max-length="32"
            show-word-limit
          />
        </a-form-item>
        <a-form-item field="userAvatar" label="头像">
          <a-space direction="vertical" fill size="medium">
            <a-space size="medium">
              <a-upload
                :custom-request="doUploadAvatar"
                :show-file-list="false"
                accept="image/jpeg,image/png,image/webp,image/gif"
              >
                <template #upload-button>
                  <a-badge
                    :offset="[-4, 4]"
                    dot
                    :dot-style="{ background: 'var(--primary-6)' }"
                  >
                    <a-avatar
                      :size="64"
                      :image-url="form.userAvatar || undefined"
                      class="avatar-preview"
                    >
                      {{ (form.userName || "?").slice(0, 1) }}
                    </a-avatar>
                  </a-badge>
                </template>
              </a-upload>
              <a-spin v-if="uploading" :size="18" />
              <span v-else class="avatar-hint">
                点击头像上传（点「保存」后生效）<br />jpg / png / webp / gif，2MB 以内
              </span>
            </a-space>
            <a-input
              v-model="form.userAvatar"
              placeholder="也可以直接粘贴图片地址"
              allow-clear
            />
          </a-space>
        </a-form-item>
        <a-form-item field="userProfile" label="个人简介">
          <a-textarea
            v-model="form.userProfile"
            placeholder="介绍一下自己"
            :max-length="512"
            show-word-limit
            :auto-size="{ minRows: 3, maxRows: 6 }"
          />
        </a-form-item>
        <a-form-item>
          <a-space>
            <a-button type="primary" html-type="submit" :loading="submitting">
              保存
            </a-button>
            <a-button @click="resetForm">重置</a-button>
          </a-space>
        </a-form-item>
      </a-form>
    </a-card>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from "vue";
import { useStore } from "vuex";
import message from "@arco-design/web-vue/es/message";
import * as authApi from "@/api/auth";
import { uploadAvatar } from "@/api/file";
import { UserUpdateMyRequest } from "@/api/auth";
import ACCESS_ENUM from "@/access/accessEnum";

const store = useStore();
const submitting = ref(false);
const uploading = ref(false);

/**
 * Arco 自定义上传：自己发请求，成败通过 option 回调告知组件。
 *
 * 上传只是第一阶段：文件存为后端的临时对象，把预览地址填进表单。
 * <b>此时头像还没生效</b> —— 用户点「保存」提交 updateMy 时，后端才把
 * 临时对象转正并写库（见后端 updateMy 的注释）。所以这里刻意
 * 不去动全局 store：右上角头像必须等保存成功后才变，用户传错了
 * 点「重置」即可，什么都不会发生。
 */
const doUploadAvatar = (option: {
  fileItem: { file?: File };
  onSuccess: () => void;
  onError: () => void;
}) => {
  const file = option.fileItem.file;
  if (!file) {
    option.onError();
    return;
  }
  uploading.value = true;
  uploadAvatar(file)
    .then((url) => {
      form.userAvatar = url;
      option.onSuccess();
      message.success("上传成功，点「保存」后生效");
    })
    .catch((error: any) => {
      option.onError();
      message.error("上传失败：" + (error?.message ?? "请稍后重试"));
    })
    .finally(() => {
      uploading.value = false;
    });
};

const loginUser = computed(() => store.state.user.loginUser ?? {});

const form = reactive<UserUpdateMyRequest>({
  userName: "",
  userAvatar: "",
  userProfile: "",
});

const roleText = computed(() => {
  switch (loginUser.value.userRole) {
    case ACCESS_ENUM.ADMIN:
      return "管理员";
    case ACCESS_ENUM.USER:
      return "普通用户";
    default:
      return "未登录";
  }
});

const roleColor = computed(() => {
  switch (loginUser.value.userRole) {
    case ACCESS_ENUM.ADMIN:
      return "red";
    case ACCESS_ENUM.USER:
      return "green";
    default:
      return "gray";
  }
});

const formatTime = (value?: string) => {
  if (!value) return "-";
  return String(value).replace("T", " ");
};

/** 用 store 里的用户信息回填表单 */
const resetForm = () => {
  form.userName = loginUser.value.userName ?? "";
  form.userAvatar = loginUser.value.userAvatar ?? "";
  form.userProfile = loginUser.value.userProfile ?? "";
};

// 首次进入和登录用户信息变化时都同步一次表单
onMounted(resetForm);
watch(loginUser, resetForm, { deep: true });

const handleSubmit = async () => {
  if (submitting.value) return;
  submitting.value = true;
  try {
    await authApi.updateMy({
      userName: form.userName,
      userAvatar: form.userAvatar,
      userProfile: form.userProfile,
    });
    message.success("保存成功");
    // 重新拉一次，保证 store 与后端一致
    await store.dispatch("user/getLoginUser");
  } catch (error: any) {
    message.error("保存失败：" + (error?.message ?? "请稍后重试"));
  } finally {
    submitting.value = false;
  }
};
</script>

<style scoped>
.avatar-preview {
  cursor: pointer;
  background: #f2f3f7;
  color: #4e5969;
  font-size: 24px;
}

.avatar-hint {
  font-size: 12px;
  line-height: 1.7;
  color: var(--color-text-3, #86909c);
}
</style>
