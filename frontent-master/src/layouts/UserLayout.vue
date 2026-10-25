<template>
  <div id="userLayout">
    <div class="layout-inner">
      <div class="brand" @click="$router.push('/')">
        <span class="brand-mark">OJ</span>
        <span class="brand-text">
          <div class="brand-name">OJ 在线判题</div>
          <div class="brand-desc">Online Judge</div>
        </span>
      </div>
      <div class="panel">
        <router-view />
      </div>
      <div class="foot">写代码 · 提交 · 立刻知道对不对</div>
    </div>
  </div>
</template>

<style scoped>
#userLayout {
  min-height: 100vh;
  display: flex;
  align-items: center;
  justify-content: center;
  background:
    radial-gradient(1200px 500px at 20% -10%, #eef1fb 0%, transparent 60%),
    radial-gradient(1000px 460px at 90% 110%, #eef3f8 0%, transparent 55%),
    var(--color-bg-2, #f5f6f9);
}

.layout-inner {
  width: 440px;
  max-width: calc(100vw - 32px);
  padding: 24px 0 16px;
}

.brand {
  display: flex;
  align-items: center;
  justify-content: center;
  margin-bottom: 20px;
  cursor: pointer;
}

.panel {
  background: var(--color-bg-1);
  border: 1px solid var(--color-border-2);
  border-radius: 10px;
  box-shadow: 0 6px 24px rgba(29, 36, 51, 0.06);
  padding: 28px 32px 24px;
}

.foot {
  margin-top: 16px;
  text-align: center;
  font-size: 12px;
  color: var(--color-text-3, #86909c);
  letter-spacing: 0.5px;
}
</style>
