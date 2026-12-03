# oj-judge

## 根据后台生成代码

```shell
openapi --input http://localhost:8121/api/v2/api-docs --output ./generated --client axios
```

## Project setup

```shell
yarn install
```

### Compiles and hot-reloads for development

```shell
yarn dev
```

### Compiles and minifies for production

```shell
yarn build
```

### Lints and fixes files

```shell
yarn lint
```

## 从 vue-cli 迁移到 Vite

本项目已从 vue-cli (webpack) 迁移到 Vite：

- `yarn serve` / `yarn dev` 启动开发服务器（端口 8080，秒级启动）
- `yarn build` 产物输出到 `dist/`
- 配置文件为根目录 `vite.config.ts`，`babel.config.js`、`vue.config.js`、`.browserslistrc` 已删除
- Monaco Editor 的 Web Worker 改为在 `src/monacoWorkers.ts` 中手动注册
