<template>
  <div
    id="code-editor"
    ref="codeEditorRef"
    :style="containerStyle"
  />
  <!--  <a-button @click="fillValue">填充值</a-button>-->
</template>

<script setup lang="ts">
// 必须在 monaco-editor 之前引入，用于注册 Web Worker
import "@/monacoWorkers";
import * as monaco from "monaco-editor";
import { computed, onMounted, ref, toRaw, watch } from "vue";

/**
 * 定义组件属性类型
 */
interface Props {
  value: string;
  language?: string;
  handleChange: (v: string) => void;
  /**
   * 只读模式。
   *
   * <p>「查看提交的源代码」页要用它 —— 那是别人的历史记录，
   * 改成可编辑既没有意义，还会让人误以为改动会被保存。
   * 只读时同时关掉小地图和行号以外的干扰，专注阅读。
   */
  readonly?: boolean;
}

/**
 * 给组件指定初始值
 */
const props = withDefaults(defineProps<Props>(), {
  value: () => "",
  language: () => "java",
  readonly: () => false,
  handleChange: (v: string) => {
    console.log(v);
  },
});

const codeEditorRef = ref();
const codeEditor = ref();

/**
 * 容器高度。
 *
 * <p>可编辑模式（做题页）固定 60vh —— 写代码时需要一个稳定的大画布。
 *
 * <p>只读模式（查看提交的源码）改成<b>按内容自适应</b>：
 * 一条 3 行的提交却在 60vh 的框里，下面全是空白，很难看。
 * 用行数估高度并夹在 [200px, 70vh] 之间：
 * 短代码不留大片空白，长代码也不会把整页撑到无法滚动。
 */
const containerStyle = computed(() => {
  if (!props.readonly) {
    return { minHeight: "400px", height: "60vh" };
  }
  const lines = (props.value ?? "").split("\n").length;
  // 每行约 20px（字号 14 + 行高），再加 20px 上下内边距与横向滚动条余量
  const estimated = lines * 20 + 28;
  // 下限 120px：3~5 行的短代码不必留出一大片空白
  // 上限 640px：长代码也不会把整页撑到要滚很久才能看到底
  const clamped = Math.min(Math.max(estimated, 120), 640);
  return { height: clamped + "px" };
});

// const fillValue = () => {
//   if (!codeEditor.value) {
//     return;
//   }
//   // 改变值
//   toRaw(codeEditor.value).setValue("新的值");
// };

watch(
  () => props.language,
  () => {
    if (codeEditor.value) {
      monaco.editor.setModelLanguage(
        toRaw(codeEditor.value).getModel(),
        props.language
      );
    }
  }
);

/**
 * 外部 value 变化时同步进编辑器。
 *
 * <p>为什么必须监听：monaco 只在 create 时用 props.value 初始化一次，
 * 之后外部改值编辑器是不知道的。切换编程语言要换代码模板时，
 * 就会一直停在旧语言的代码上。
 *
 * <p>⚠️ 一定要先比较再 setValue，否则会死循环：
 * setValue 触发 onDidChangeModelContent → handleChange 通知父组件 →
 * props.value 变化 → 又 setValue ...
 */
watch(
  () => props.value,
  (newValue) => {
    if (!codeEditor.value) {
      return;
    }
    const editor = toRaw(codeEditor.value);
    if (editor.getValue() !== (newValue ?? "")) {
      editor.setValue(newValue ?? "");
    }
  }
);

onMounted(() => {
  if (!codeEditorRef.value) {
    return;
  }
  // Hover on each property to see its docs!
  codeEditor.value = monaco.editor.create(codeEditorRef.value, {
    value: props.value,
    language: props.language,
    automaticLayout: true,
    colorDecorators: true,
    minimap: {
      // 只读查看时关掉小地图：代码通常只有几十行，小地图占地方且没帮助
      enabled: !props.readonly,
    },
    readOnly: props.readonly,
    // 只读时给个提示光标形态，让人一眼看出不能编辑
    domReadOnly: props.readonly,
    theme: "vs-dark",
    // lineNumbers: "off",
    // roundedSelection: false,
    // scrollBeyondLastLine: false,
  });

  // 编辑 监听内容变化
  codeEditor.value.onDidChangeModelContent(() => {
    props.handleChange(toRaw(codeEditor.value).getValue());
  });
});
</script>

<style scoped></style>
