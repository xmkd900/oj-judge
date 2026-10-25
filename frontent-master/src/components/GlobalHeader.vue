<template>
  <div id="globalHeader" class="header-inner">
    <div class="brand" @click="go('/')">
      <span class="brand-mark">OJ</span>
      <span class="brand-text">
        <div class="brand-name">OJ 在线判题</div>
        <div class="brand-desc">Online Judge</div>
      </span>
    </div>

    <a-menu
      mode="horizontal"
      class="nav-menu"
      :selected-keys="selectedKeys"
      @menu-item-click="doMenuClick"
    >
      <a-menu-item v-for="item in visibleRoutes" :key="item.path">
        {{ item.name }}
      </a-menu-item>
    </a-menu>

    <div class="user-area">
      <!-- 已登录：头像 + 下拉菜单（个人中心 / 退出登录） -->
      <a-dropdown v-if="isLogin" @select="onUserMenuSelect">
        <a-button type="text" class="user-trigger">
          <a-space :size="8">
            <a-avatar :size="26" :image-url="loginUser.userAvatar || undefined">
              {{ (loginUser.userName || "?").slice(0, 1) }}
            </a-avatar>
            <span class="user-name">{{ loginUser.userName || "未命名" }}</span>
          </a-space>
        </a-button>
        <template #content>
          <a-doption value="profile">个人中心</a-doption>
          <a-doption value="logout">退出登录</a-doption>
        </template>
      </a-dropdown>

      <!-- 未登录：登录 / 注册 -->
      <a-space v-else :size="8">
        <a-button type="text" @click="go('/user/login')">登录</a-button>
        <a-button type="primary" size="small" @click="go('/user/register')">
          注册
        </a-button>
      </a-space>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, ref } from "vue";
import { useRoute, useRouter } from "vue-router";
import { useStore } from "vuex";
import message from "@arco-design/web-vue/es/message";
import { routes } from "../router/routes";
import checkAccess from "@/access/checkAccess";
import ACCESS_ENUM from "@/access/accessEnum";

const router = useRouter();
const route = useRoute();
const store = useStore();

const loginUser = computed(() => store.state.user.loginUser ?? {});

const isLogin = computed(() => {
  const role = loginUser.value.userRole;
  return !!role && role !== ACCESS_ENUM.NOT_LOGIN;
});

// 展示在菜单的路由数组（按权限过滤）
const visibleRoutes = computed(() => {
  return routes.filter((item) => {
    if (item.meta?.hideInMenu) {
      return false;
    }
    return checkAccess(store.state.user.loginUser, item?.meta?.access as string);
  });
});

// 默认主页
const selectedKeys = ref(["/"]);

// 路由跳转后，更新选中的菜单项
router.afterEach((to) => {
  selectedKeys.value = [to.path];
});

const doMenuClick = (key: string) => {
  router.push({ path: key });
};

/** 跳登录/注册时带上当前地址，方便登录完原路返回 */
const go = (path: string) => {
  router.push({
    path,
    query: route.path.startsWith("/user") ? {} : { redirect: route.fullPath },
  });
};

const onUserMenuSelect = async (value: string) => {
  if (value === "profile") {
    router.push("/user/profile");
    return;
  }
  if (value === "logout") {
    await store.dispatch("user/userLogout");
    message.success("已退出登录");
    await router.push({ path: "/user/login", replace: true });
  }
};
</script>

<style scoped>
.header-inner {
  display: flex;
  align-items: center;
  max-width: 1280px;
  margin: 0 auto;
}

.brand {
  display: flex;
  align-items: center;
  flex: none;
  cursor: pointer;
  padding: 0 20px 0 4px;
}

.nav-menu {
  flex: 1;
  min-width: 0;
}

.user-area {
  flex: none;
  display: flex;
  justify-content: flex-end;
  align-items: center;
  padding-left: 12px;
}

.user-trigger {
  height: 40px;
  padding: 0 10px;
}

.user-name {
  max-width: 96px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  color: var(--color-text-1);
  font-size: 13px;
}
</style>
