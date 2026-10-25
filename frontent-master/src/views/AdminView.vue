<template>
  <div class="page-shell">
    <h2 class="page-title">管理后台</h2>
    <p class="page-subtitle">题目与用户的日常管理入口</p>
    <div class="admin-grid">
      <div class="admin-card" @click="$router.push('/manage/question/')">
        <div class="admin-card-title">管理题目</div>
        <div class="admin-card-desc">查看、修改或删除已有题目</div>
      </div>
      <div class="admin-card" @click="$router.push('/add/question')">
        <div class="admin-card-title">创建题目</div>
        <div class="admin-card-desc">录入新题面、判题用例与限制</div>
      </div>
      <div class="admin-card" @click="$router.push('/admin/user')">
        <div class="admin-card-title">用户管理</div>
        <div class="admin-card-desc">搜索用户、调整角色与封禁解封</div>
      </div>
      <div class="admin-card" @click="$router.push('/question_submit')">
        <div class="admin-card-title">全部提交</div>
        <div class="admin-card-desc">查看所有人的判题记录与报错详情</div>
      </div>
    </div>
  </div>
</template>

<script lang="ts">
import { defineComponent } from "vue";

export default defineComponent({
  name: "AdminView",
});
</script>

<style scoped>
.admin-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(220px, 1fr));
  gap: 16px;
}

.admin-card {
  background: var(--color-bg-1);
  border: 1px solid var(--color-border-2);
  border-radius: 8px;
  padding: 18px 20px;
  cursor: pointer;
  transition: box-shadow 0.15s ease, transform 0.15s ease;
}

.admin-card:hover {
  box-shadow: 0 6px 16px rgba(29, 36, 51, 0.08);
  transform: translateY(-2px);
}

.admin-card-title {
  font-size: 15px;
  font-weight: 600;
  margin-bottom: 6px;
}

.admin-card-desc {
  font-size: 13px;
  color: var(--color-text-3, #86909c);
}
</style>
