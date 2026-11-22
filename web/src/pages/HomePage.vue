<script setup lang="ts">
import { computed, onMounted, ref } from 'vue';
import { useRouter } from 'vue-router';
import { api } from '../api/client';
import type { ProjectView } from '../api/types';
import Composer from '../components/Composer.vue';
import ProjectCard from '../components/ProjectCard.vue';

import { BLANK, STARTERS } from '../story/starters';

const router = useRouter();
const composer = ref<InstanceType<typeof Composer> | null>(null);
/** A template with blanks: the first blank is selected, so typing fills it. The select goes back to its label. */
function startGenre(e: Event) {
  const select = e.target as HTMLSelectElement;
  const s = STARTERS.find((x) => x.genre === select.value);
  select.value = '';
  if (!s) return;
  const at = s.template.indexOf(BLANK);
  void composer.value?.setText(s.template, at, at + BLANK.length);
}
const submitting = ref(false);
const error = ref('');
const projects = ref<ProjectView[]>([]);
const loading = ref(true);
const query = ref('');
/** Checks that are not ready yet; 0 when ready or when the setup request fails. */
const setupMissing = ref(0);

const shown = computed(() => {
  const q = query.value.trim().toLowerCase();
  return [...projects.value]
    .sort((a, b) => b.createdAt.localeCompare(a.createdAt))
    .filter((p) => !q || p.title.toLowerCase().includes(q) || p.prompt.toLowerCase().includes(q));
});

onMounted(async () => {
  api.getSetup()
    .then((s) => { setupMissing.value = s.ready ? 0 : s.checks.filter((c) => !c.ok).length; })
    .catch(() => { /* backend down: the page cannot work anyway, stay quiet */ });
  try {
    projects.value = await api.listProjects();
  } catch (e) {
    error.value = (e as Error).message;
  } finally {
    loading.value = false;
  }
});

async function create(prompt: string) {
  if (submitting.value) return;
  submitting.value = true;
  error.value = '';
  try {
    const created = await api.createProject(prompt);
    await router.push(`/projects/${created.projectId}`);
  } catch (e) {
    error.value = (e as Error).message;
    submitting.value = false;
  }
}
</script>

<template>
  <div class="home">
    <p v-if="setupMissing > 0" class="setup-banner" data-test="setup-banner">
      还有 {{ setupMissing }} 项没准备好，生成会失败。<router-link to="/setup">查看自检</router-link>
    </p>
    <section class="hero">
      <h1>想玩个什么游戏？</h1>
      <p class="lead">一句话描述就行。Claude 写代码，Codex 审查，AI 试玩员亲自玩过一局才交给你。</p>
      <Composer
        ref="composer"
        placeholder="描述你想要的小游戏，例如：一个躲陨石的太空飞船游戏，方向键移动，撞到就结束（Ctrl + Enter 发送）"
        :submitting="submitting"
        @submit="create"
      />
      <div class="starters" data-test="examples">
        <span class="starters-label">试试这些</span>
        <button
          v-for="s in STARTERS"
          :key="s.genre"
          type="button"
          class="starter"
          data-test="example"
          :title="s.example"
          @click="composer?.setText(s.example)"
        >{{ s.label }}</button>
        <select class="starter genre" value="" data-test="genre" aria-label="按类型开始" @change="startGenre">
          <option value="" disabled>按类型开始</option>
          <option v-for="s in STARTERS" :key="s.genre" :value="s.genre">{{ s.genre }}</option>
        </select>
      </div>
      <p v-if="error" class="error-text">{{ error }}</p>
    </section>

    <section class="mine">
      <div class="mine-head">
        <h2>我的游戏</h2>
        <span class="muted">{{ shown.length }} 个</span>
      </div>
      <label v-if="projects.length > 0" class="search">
        <svg viewBox="0 0 24 24" width="20" height="20" aria-hidden="true"><circle cx="11" cy="11" r="7" fill="none" stroke="currentColor" stroke-width="2"/><path d="m20 20-3.5-3.5" stroke="currentColor" stroke-width="2" stroke-linecap="round"/></svg>
        <input v-model="query" type="search" placeholder="搜索游戏" data-test="search" />
      </label>

      <p v-if="loading" class="muted">加载中…</p>
      <p v-else-if="projects.length === 0" class="muted empty">还没有游戏。在上面描述一个，几分钟后就能玩。</p>
      <p v-else-if="shown.length === 0" class="muted empty">没有匹配的游戏</p>
      <div v-else class="cards">
        <ProjectCard v-for="p in shown" :key="p.id" :project="p" />
      </div>
    </section>
  </div>
</template>

<style scoped>
.home { max-width: 1200px; margin: 0 auto; padding: 0 24px 64px; }
.setup-banner { max-width: 820px; margin: 16px auto 0; padding: 10px 18px; border-radius: var(--radius); background: #fdecc8; color: #7a4f01; font-size: 14px; }
.setup-banner a { color: inherit; font-weight: 500; text-decoration: underline; text-underline-offset: 2px; }
.setup-banner + .hero { margin-top: 32px; }
.hero { max-width: 820px; margin: 56px auto 0; }
.hero h1 { font-size: 44px; line-height: 1.15; margin: 0 0 12px; letter-spacing: -.5px; }
.lead { margin: 0 0 24px; font-size: 16px; color: var(--text-2); }
.hero .error-text { margin: 10px 4px 0; }
.starters { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; margin: 14px 4px 0; }
.starters-label { font-size: 13.5px; color: var(--muted); margin-right: 2px; white-space: nowrap; }
.starter { flex: none; height: 32px; padding: 0 14px; border-radius: 999px; border: 0; background: var(--surface); color: var(--text-2); font: inherit; font-size: 13.5px; cursor: pointer; white-space: nowrap; }
.starter:hover { background: var(--tonal); color: var(--on-tonal); }
.genre { appearance: none; padding: 0 30px 0 14px; outline: 0; color: var(--accent); background: var(--surface) url("data:image/svg+xml,%3Csvg xmlns='http://www.w3.org/2000/svg' width='10' height='6'%3E%3Cpath d='M1 1l4 4 4-4' fill='none' stroke='%230b57d0' stroke-width='1.5'/%3E%3C/svg%3E") no-repeat right 12px center; }
.genre:hover { background-color: var(--tonal); }
.genre:focus-visible { box-shadow: 0 0 0 2px var(--accent); }
@media (max-width: 760px) {
  /* One line that scrolls sideways instead of a wall of chips. */
  .starters { flex-wrap: nowrap; overflow-x: auto; margin: 12px -24px 0; padding: 0 24px 4px; scrollbar-width: none; }
  .starters::-webkit-scrollbar { display: none; }
}
.mine { margin-top: 64px; }
.mine-head { display: flex; align-items: baseline; gap: 12px; margin-bottom: 16px; }
.mine-head h2 { font-size: 22px; margin: 0; }
.search { margin-bottom: 20px; }
.empty { padding: 24px 0; }
.cards { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 20px; }
@media (max-width: 960px) { .cards { grid-template-columns: repeat(2, minmax(0, 1fr)); } }
@media (max-width: 620px) {
  .cards { grid-template-columns: 1fr; }
  .hero { margin-top: 32px; }
  .hero h1 { font-size: 34px; }
}
</style>
