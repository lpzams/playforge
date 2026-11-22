<script setup lang="ts">
import { computed, onMounted, ref } from 'vue';
import { api } from '../api/client';
import type { SetupCheck, SetupView } from '../api/types';

/** Display order fixed by the spec; unknown ids go last. */
const ORDER = ['docker', 'image', 'gateway', 'claude-api', 'codex-api', 'claude', 'codex', 'workspace', 'web', 'node'];
const rank = (id: string) => (ORDER.indexOf(id) + 1 || ORDER.length + 1);

const setup = ref<SetupView | null>(null);
const loading = ref(true);
const error = ref('');
const copied = ref<string | null>(null);
const canCopy = typeof navigator !== 'undefined' && !!navigator.clipboard?.writeText;
let seq = 0;

const checks = computed<SetupCheck[]>(() =>
  [...(setup.value?.checks ?? [])].sort((a, b) => rank(a.id) - rank(b.id)));
const failing = computed(() => checks.value.filter((c) => !c.ok).length);

async function load() {
  const mine = ++seq;
  loading.value = true;
  error.value = '';
  try {
    const result = await api.getSetup(true);
    if (mine === seq) setup.value = result;
  } catch (e) {
    if (mine === seq) {
      setup.value = null;
      error.value = `自检请求失败：${(e as Error).message}`;
    }
  } finally {
    if (mine === seq) loading.value = false;
  }
}

async function copy(check: SetupCheck) {
  if (!check.fix) return;
  try {
    await navigator.clipboard.writeText(check.fix);
    copied.value = check.id;
    setTimeout(() => { if (copied.value === check.id) copied.value = null; }, 1500);
  } catch {
    // clipboard denied: the command is still visible to select by hand
  }
}

onMounted(load);
</script>

<template>
  <div class="setup">
    <header class="head">
      <div>
        <h1>环境自检</h1>
        <p v-if="loading" class="summary muted">检查中…</p>
        <p v-else-if="error" class="summary error-text">{{ error }}</p>
        <p v-else-if="setup?.ready" class="summary ok-text">都准备好了，可以开始生成游戏。</p>
        <p v-else-if="setup" class="summary">还有 {{ failing }} 项没准备好，按下面的提示补齐后重新检查。</p>
      </div>
      <button class="pill tonal" data-test="recheck" :disabled="loading" @click="load">重新检查</button>
    </header>

    <ul v-if="checks.length" class="checks">
      <li v-for="c in checks" :key="c.id" class="check" :class="{ ok: c.ok }" data-test="check" :data-id="c.id">
        <span class="mark" :aria-label="c.ok ? '通过' : '未通过'">
          <svg v-if="c.ok" viewBox="0 0 24 24" width="18" height="18" aria-hidden="true"><path d="m5 12.5 4.5 4.5L19 7.5" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round"/></svg>
          <svg v-else viewBox="0 0 24 24" width="18" height="18" aria-hidden="true"><path d="M12 7v6" stroke="currentColor" stroke-width="2.2" stroke-linecap="round"/><circle cx="12" cy="17" r="1.3" fill="currentColor"/></svg>
        </span>
        <div class="body">
          <div class="label">{{ c.label }}</div>
          <p class="detail plain-text">{{ c.detail }}</p>
          <div v-if="!c.ok && c.fix" class="fix" data-test="fix">
            <code>{{ c.fix }}</code>
            <button v-if="canCopy" class="chip copy" data-test="copy" @click="copy(c)">{{ copied === c.id ? '已复制' : '复制' }}</button>
          </div>
        </div>
      </li>
    </ul>
  </div>
</template>

<style scoped>
.setup { max-width: 820px; margin: 0 auto; padding: 0 24px 64px; }
.head { display: flex; align-items: flex-start; justify-content: space-between; gap: 16px; margin-top: 40px; }
.head h1 { font-size: 32px; line-height: 1.2; margin: 0 0 6px; letter-spacing: -.3px; }
.summary { margin: 0; font-size: 14.5px; }
.ok-text { color: var(--ok); }
.checks { list-style: none; margin: 28px 0 0; padding: 0; border-radius: var(--radius-lg); background: var(--surface); overflow: hidden; }
.check { display: grid; grid-template-columns: 28px minmax(0, 1fr); gap: 12px; padding: 16px 20px; }
.check + .check { border-top: 1px solid var(--line); }
.mark { width: 28px; height: 28px; border-radius: 50%; display: grid; place-items: center; background: #fbe4e2; color: var(--danger); }
.check.ok .mark { background: #dcefe0; color: var(--ok); }
.label { color: var(--text); font-weight: 500; padding-top: 2px; }
.detail { margin: 2px 0 0; font-size: 13.5px; color: var(--muted); }
.check:not(.ok) .detail { color: var(--text-2); }
.fix { display: flex; align-items: flex-start; gap: 10px; margin-top: 10px; padding: 10px 12px; border-radius: 12px; background: var(--bg); }
.fix code { flex: 1; min-width: 0; font: 12.5px/1.6 ui-monospace, "Cascadia Code", Consolas, monospace; color: var(--text); white-space: pre-wrap; word-break: break-all; }
.copy { flex-shrink: 0; height: 28px; padding: 0 12px; font-size: 12.5px; }
@media (max-width: 760px) {
  .setup { padding: 0 16px 48px; }
  .head { flex-direction: column; margin-top: 24px; }
  .head h1 { font-size: 26px; }
  .check { padding: 14px 14px; }
  .fix { flex-direction: column; align-items: stretch; }
  .copy { align-self: flex-end; }
}
</style>
