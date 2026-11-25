<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue';
import { api, isActive } from '../api/client';
import { openRunStream, type RunStream } from '../api/events';
import type { ProjectView, PublishResult, RunEvent, RunView } from '../api/types';
import { adviceFor, duration, failureKind } from '../story/story';
import Composer from '../components/Composer.vue';
import GameStage from '../components/GameStage.vue';
import RunStory from '../components/RunStory.vue';
import MarkupLayer from '../components/MarkupLayer.vue';
import { annotate, MAX_BOXES, type Box, type Snapshot } from '../markup/markup';

const props = defineProps<{ id: string }>();

const project = ref<ProjectView | null>(null);
const error = ref('');
const selectedRunId = ref<number | null>(null);
const events = ref<RunEvent[]>([]);
const previewVersion = ref(0);
const submitting = ref(false);
const stage = ref<InstanceType<typeof GameStage> | null>(null);
const composer = ref<InstanceType<typeof Composer> | null>(null);
let stream: RunStream | null = null;

const runs = computed(() => project.value?.runs ?? []);
const latest = computed(() => runs.value[runs.value.length - 1] ?? null);
const active = computed(() => !!latest.value && isActive(latest.value.status));
const selected = computed(() => runs.value.find((r) => r.id === selectedRunId.value) ?? null);
const name = computed(() => (project.value?.title ?? '').split(/[：:]/)[0].replace(/^一个/, ''));
/** The screenshots on disk belong to the build in /preview: the last successful version. */
const previewRunId = computed(() => [...runs.value].reverse().find((r) => r.status === 'SUCCEEDED')?.id ?? null);

const versionLabel = (r: RunView) => `第 ${runs.value.indexOf(r) + 1} 版`;
/** For a RESTORE run: the number of the version it brought back. */
const restoredVersion = (r: RunView) => {
  if (r.kind !== 'RESTORE') return null;
  const i = runs.value.findIndex((x) => x.id === r.restoredFrom);
  return i < 0 ? null : i + 1;
};
const storyLabel = (r: RunView) => {
  if (r.kind === 'RESTORE') return restoredVersion(r) ? `回到第 ${restoredVersion(r)} 版` : r.instruction;
  return runs.value.indexOf(r) === 0 ? '一句话需求' : `修改需求（${versionLabel(r)}）`;
};
/** A succeeded old version that cannot be brought back in seconds: made before builds were archived. */
const noArchive = computed(() => !!selected.value && selected.value.status === 'SUCCEEDED'
  && !selected.value.restorable && selected.value.id !== previewRunId.value);
const took = (r: RunView) => (r.startedAt && r.finishedAt ? duration(Date.parse(r.finishedAt) - Date.parse(r.startedAt)) : '');

const meta = computed(() => {
  const r = latest.value;
  if (!r) return '';
  const parts = [`共 ${runs.value.length} 版`];
  if (isActive(r.status)) parts.push(`正在生成${versionLabel(r)}`);
  else if (r.status === 'FAILED') parts.push(`${versionLabel(r)}生成失败`);
  else if (r.status === 'CANCELLED') parts.push(`${versionLabel(r)}已取消`);
  else if (took(r)) parts.push(`${versionLabel(r)}用时 ${took(r)}`);
  return parts.join(' · ');
});

let loads = 0;

/** Loads are fired by many events; only the newest response may land (an older one could show a stale status). */
async function load() {
  const mine = ++loads;
  try {
    const p = await api.getProject(props.id);
    if (mine !== loads) return;
    project.value = p;
    error.value = '';
    if (selectedRunId.value == null || !runs.value.some((r) => r.id === selectedRunId.value)) {
      selectedRunId.value = latest.value?.id ?? null;
    }
  } catch (e) {
    if (mine === loads) error.value = (e as Error).message;
  }
}

/** Shows one version: the stream replays its history, then follows it live until RUN_FINISHED. */
function follow(runId: number | null) {
  stream?.close();
  stream = null;
  events.value = [];
  if (runId == null) return;
  stream = openRunStream(runId, (e) => {
    events.value.push(e);
    if (e.type === 'STEP_FINISHED' || e.type === 'RUN_FINISHED') void load();
  }, () => {});
}

watch(selectedRunId, (id) => follow(id));

// The game reloads when the newest version finishes, whichever version is being looked at.
watch(() => latest.value, (now, before) => {
  if (now && before && now.id === before.id && isActive(before.status) && !isActive(now.status)) previewVersion.value++;
});

// Looking at an older version while a new one generates: its stream has ended, so poll the project instead.
const POLL_MS = 4000;
let poll: ReturnType<typeof setInterval> | null = null;
watch(() => active.value && selectedRunId.value !== latest.value?.id, (needed) => {
  if (poll) clearInterval(poll);
  poll = needed ? setInterval(() => void load(), POLL_MS) : null;
});

// Circle to edit: a frozen snapshot of the game over the stage, with the boxes the player drew on it.
const marking = ref<Snapshot | null>(null);
const boxes = ref<Box[]>([]);
const capturing = ref(false);

async function startMarking() {
  if (!stage.value) return;
  capturing.value = true;
  error.value = '';
  try {
    marking.value = await stage.value.capture();
    boxes.value = [];
    composer.value?.focus();
  } catch {
    error.value = '这个游戏的画面截取不到（比如 3D 画布），可以直接用文字描述要改的地方。';
  } finally {
    capturing.value = false;
  }
}

function stopMarking() {
  marking.value = null;
  boxes.value = [];
}

async function followUp(text: string) {
  submitting.value = true;
  try {
    const shot = marking.value;
    const markup = shot && boxes.value.length
      ? { image: await annotate(shot.image, boxes.value), canvas: { width: shot.width, height: shot.height }, boxes: boxes.value }
      : undefined;
    const created = await api.createRun(props.id, text, markup);
    composer.value?.clear();
    stopMarking();
    await load();
    selectedRunId.value = created.runId;
  } catch (e) {
    error.value = (e as Error).message;
  } finally {
    submitting.value = false;
  }
}

// Going back to a version: a new version with the old code and build, made in seconds by the server.
const restoring = ref(false);
const restoreError = ref('');
watch(selectedRunId, () => { restoreError.value = ''; });

async function restore() {
  if (!selected.value) return;
  restoring.value = true;
  restoreError.value = '';
  try {
    const created = await api.restoreRun(props.id, selected.value.id);
    await load();
    selectedRunId.value = created.runId;
    previewVersion.value++;
  } catch (e) {
    restoreError.value = (e as Error).message;
  } finally {
    restoring.value = false;
  }
}

// After a failed or cancelled newest version: advice for its failure, retry as-is, or rephrase the request.
const retryable = computed(() => !!selected.value && selected.value === latest.value
  && (selected.value.status === 'FAILED' || selected.value.status === 'CANCELLED'));
const advice = computed(() => {
  if (selected.value?.status !== 'FAILED') return null;
  const finished = events.value.find((e) => e.type === 'RUN_FINISHED');
  return adviceFor(failureKind(selected.value.error ?? (finished?.payload.reason as string | undefined)));
});
const retrying = ref(false);
const retryError = ref('');
watch(selectedRunId, () => { retryError.value = ''; });

// Continue keeps the failed version's code (not for a single-agent project). When that code was written (or a
// continued version carried it over) the new version starts at the review ("接着修"); when writing it never finished
// (e.g. it timed out), it writes on from the half-written code ("接着写"). Whether anything was left to continue is
// the server's call: it checks the workspace and refuses with a reason.
const continuable = computed(() => retryable.value && selected.value!.pipeline !== 'SINGLE');
const continueWrites = computed(() => {
  const r = selected.value;
  if (!r) return false;
  const coded = (r.continueOf != null && !r.continueCode) || r.steps.some((s) => s.type === 'CODE' && s.status === 'DONE');
  return !coded;
});
/** For a run that kept a failed version's code: that version's number. */
const continuedVersion = (r: RunView) => {
  if (r.continueOf == null) return null;
  const i = runs.value.findIndex((x) => x.id === r.continueOf);
  return i < 0 ? null : i + 1;
};

async function retry(keepCode = false) {
  if (!selected.value) return;
  retrying.value = true;
  retryError.value = '';
  try {
    const created = keepCode
      ? await api.continueRun(props.id, selected.value.id)
      : await api.retryRun(props.id, selected.value.id);
    await load();
    selectedRunId.value = created.runId;
  } catch (e) {
    retryError.value = (e as Error).message;
  } finally {
    retrying.value = false;
  }
}

function rephrase() {
  if (selected.value) void composer.value?.setText(selected.value.instruction);
}

// Download menu: the source code / the built game of the version being looked at.
const downloadOpen = ref(false);
const downloadBox = ref<HTMLElement | null>(null);
const downloadable = computed(() => selected.value?.status === 'SUCCEEDED');
watch(selectedRunId, () => { downloadOpen.value = false; });
function onDocPointer(e: Event) {
  if (downloadOpen.value && downloadBox.value && !downloadBox.value.contains(e.target as Node)) downloadOpen.value = false;
}
function onDocKey(e: KeyboardEvent) {
  if (e.key === 'Escape') downloadOpen.value = false;
}

// Adding to the showcase: the server exports the game into showcase/site; committing and pushing stays with the user.
const publishing = ref(false);
const published = ref<PublishResult | null>(null);
const publishError = ref('');
const copied = ref(false);
/** One command per line: Windows PowerShell 5.1 can't run `a && b`. */
const hintLines = computed(() => (published.value?.pushHint ?? '').split('\n'));

async function publish() {
  publishing.value = true;
  publishError.value = '';
  published.value = null;
  copied.value = false;
  try {
    published.value = await api.publish(props.id);
  } catch (e) {
    publishError.value = (e as Error).message;
  } finally {
    publishing.value = false;
  }
}

async function copyHint() {
  if (!published.value || !navigator.clipboard) return;
  try {
    await navigator.clipboard.writeText(published.value.pushHint);
    copied.value = true;
  } catch {
    // clipboard refused (not focused / not allowed): the command is still there to select by hand
  }
}

async function cancel() {
  if (!latest.value) return;
  try {
    await api.cancelRun(latest.value.id);
    await load();
  } catch (e) {
    error.value = (e as Error).message;
  }
}

onMounted(() => {
  void load();
  document.addEventListener('pointerdown', onDocPointer);
  document.addEventListener('keydown', onDocKey);
});
onUnmounted(() => {
  document.removeEventListener('pointerdown', onDocPointer);
  document.removeEventListener('keydown', onDocKey);
  stream?.close();
  if (poll) clearInterval(poll);
});
</script>

<template>
  <div v-if="project" class="project">
    <GameStage ref="stage" :project-id="project.id" :available="project.previewAvailable" :version="previewVersion" :title="name">
      <p v-if="active" class="muted">正在生成，完成后会自动出现</p>
      <template v-if="marking" #overlay>
        <MarkupLayer v-model="boxes" :image="marking.image" :width="marking.width" :height="marking.height" />
      </template>
    </GameStage>
    <p v-if="marking" class="mark-hint" data-test="markup-hint">
      在画面上拖动，框出要改的地方（最多 {{ MAX_BOXES }} 处），再在下面说怎么改，可以说“框 1”。
    </p>

    <header class="game-head">
      <div class="title-block">
        <div class="title-line">
          <h1>{{ name }}</h1>
          <span
            v-if="project.pipeline === 'SINGLE'"
            class="single-tag"
            data-test="single-tag"
            title="对照组：一个 Agent 直接交付，没有审查和修复，试玩只记录结果"
          >单 Agent 对照</span>
        </div>
        <div class="meta">{{ meta }}</div>
      </div>
      <div class="actions">
        <template v-if="project.previewAvailable">
          <button v-if="marking" type="button" class="pill plain" data-test="markup-stop" @click="stopMarking">退出圈选</button>
          <button
            v-else-if="!active"
            type="button"
            class="pill plain"
            data-test="markup-start"
            :disabled="capturing"
            @click="startMarking"
          >圈选修改</button>
          <button type="button" class="pill plain" :disabled="!!marking" @click="stage?.reload()">重新开始</button>
          <button type="button" class="pill plain" @click="stage?.fullscreen()">全屏</button>
          <a class="pill tonal" :href="`/preview/${project.id}/`" target="_blank" rel="noopener">新窗口</a>
        </template>
        <div ref="downloadBox" class="download">
          <button
            type="button"
            class="pill plain"
            data-test="download"
            aria-haspopup="menu"
            :aria-expanded="downloadOpen"
            :disabled="!selected"
            @click="downloadOpen = !downloadOpen"
          >下载</button>
          <div v-if="downloadOpen && selected" class="menu" role="menu" data-test="download-menu">
            <template v-if="downloadable">
              <a class="menu-item" role="menuitem" data-test="download-source" :href="api.sourceZipUrl(project.id, selected.id)" download @click="downloadOpen = false">下载源码（zip）</a>
              <a v-if="!noArchive" class="menu-item" role="menuitem" data-test="download-game" :href="api.gameZipUrl(project.id, selected.id)" download @click="downloadOpen = false">下载可直接玩的版本（zip）</a>
              <template v-else>
                <span class="menu-item off" role="menuitem" aria-disabled="true" data-test="download-game">下载可直接玩的版本（zip）</span>
                <span class="menu-note">{{ versionLabel(selected) }}没有留存构建产物，只能下载源码</span>
              </template>
            </template>
            <template v-else>
              <span class="menu-item off" role="menuitem" aria-disabled="true" data-test="download-source">下载源码（zip）</span>
              <span class="menu-item off" role="menuitem" aria-disabled="true" data-test="download-game">下载可直接玩的版本（zip）</span>
              <span class="menu-note">{{ versionLabel(selected) }}没有生成成功，没有可下载的内容</span>
            </template>
          </div>
        </div>
        <button
          type="button"
          class="pill plain"
          data-test="publish"
          :disabled="!project.previewAvailable || active || publishing"
          @click="publish"
        >{{ publishing ? '正在导出…' : '加入作品展' }}</button>
      </div>
    </header>

    <section v-if="published" class="publish-card" data-test="publish-result">
      <button type="button" class="close" aria-label="关闭" data-test="publish-close" @click="published = null">×</button>
      <p>已加入作品展目录（showcase/site）。提交并推送后，GitHub Actions 会自动部署：</p>
      <div class="hint-row">
        <code data-test="push-hint"><template v-for="(line, i) in hintLines" :key="i"><span data-test="push-hint-line">{{ line }}</span>{{ i < hintLines.length - 1 ? '\n' : '' }}</template></code>
        <button type="button" class="pill tonal copy" data-test="copy-hint" @click="copyHint">{{ copied ? '已复制' : '复制' }}</button>
      </div>
      <a v-if="published.siteUrl" class="site-link" data-test="site-link" :href="published.siteUrl" target="_blank" rel="noopener">打开作品展</a>
    </section>
    <p v-if="publishError" class="error-text head-note" data-test="publish-error">{{ publishError }}</p>

    <p v-if="error" class="error-text">{{ error }}</p>

    <section class="follow">
      <Composer
        ref="composer"
        test-id="follow-up"
        :disabled="active"
        :submitting="submitting"
        :placeholder="active ? '正在生成中，完成后可以继续修改'
          : marking ? '说说框里要怎么改，例如：框 1 的分数放大一点（Ctrl + Enter 发送）'
          : '继续修改，例如：速度再快一点、加一个最高分记录（Ctrl + Enter 发送）'"
        @submit="followUp"
      >
        <template v-if="marking" #left>
          <span class="marked-count" data-test="markup-count">{{ boxes.length ? `已圈 ${boxes.length} 处` : '还没有圈选，发送时只带文字' }}</span>
        </template>
        <template v-if="active" #right>
          <span class="live">正在生成{{ latest ? versionLabel(latest) : '' }}…</span>
          <button type="button" class="pill plain" data-test="cancel" @click="cancel">取消</button>
        </template>
      </Composer>
    </section>

    <section class="story">
      <div class="story-head">
        <h2>它是怎么做出来的</h2>
        <div v-if="runs.length > 1" class="versions">
          <button
            v-for="r in runs"
            :key="r.id"
            type="button"
            class="chip"
            data-test="run"
            :aria-pressed="r.id === selectedRunId"
            @click="selectedRunId = r.id"
          >
            {{ versionLabel(r) }}<span v-if="restoredVersion(r)">（回到第 {{ restoredVersion(r) }} 版）</span><span v-if="isActive(r.status)">（生成中）</span><span v-else-if="r.status === 'FAILED'">（失败）</span><span v-else-if="r.status === 'CANCELLED'">（已取消）</span>
          </button>
        </div>
        <button
          v-if="selected?.restorable"
          type="button"
          class="pill tonal restore"
          data-test="restore"
          :disabled="active || restoring"
          @click="restore"
        >回到这一版</button>
      </div>
      <p v-if="restoreError" class="error-text story-note" data-test="restore-error">{{ restoreError }}</p>
      <p v-else-if="noArchive" class="muted story-note" data-test="no-archive">
        这一版是回退功能上线前生成的，没有留存构建产物，不能一键回到；可以用文字描述让 AI 改回去。
      </p>
      <RunStory
        v-if="selected"
        :events="events"
        :instruction="selected.instruction"
        :label="storyLabel(selected)"
        :restored-version="restoredVersion(selected)"
        :continued-version="continuedVersion(selected)"
        :continued-code="!!selected.continueCode"
        :follow-up="runs.indexOf(selected) > 0"
        :single="selected.pipeline === 'SINGLE'"
        :markup-image="selected.markup ? api.markupImageUrl(selected.id) : null"
        :preview-base="selected.id === previewRunId ? `/preview/${project.id}/` : null"
      >
        <div v-if="retryable" class="retry" data-test="retry-box">
          <p v-if="advice" class="advice" data-test="retry-advice">{{ advice }}</p>
          <div class="retry-actions">
            <button type="button" class="pill tonal" data-test="retry" :disabled="retrying" @click="retry()">重试这一版</button>
            <button v-if="continuable" type="button" class="pill tonal" data-test="continue" :disabled="retrying"
              @click="retry(true)">{{ continueWrites ? '接着写（保留已写的代码）' : '接着修（保留代码）' }}</button>
            <button type="button" class="pill plain" data-test="rephrase" @click="rephrase">换个说法</button>
          </div>
          <p v-if="continuable" class="muted continue-note" data-test="continue-note">
            {{ continueWrites ? '不从头重写，接着上次没写完的代码继续' : '不重写代码，从审查接着走' }}</p>
          <p v-if="retryError" class="error-text" data-test="retry-error">{{ retryError }}</p>
        </div>
      </RunStory>
    </section>
  </div>
  <p v-else-if="error" class="error-text page-error">{{ error }}</p>
  <p v-else class="muted page-error">加载中…</p>
</template>

<style scoped>
.project { max-width: 1400px; margin: 0 auto; padding: 4px 24px 64px; }
.game-head { display: flex; align-items: center; gap: 24px; margin: 18px auto 0; max-width: 1100px; }
.title-block { min-width: 0; margin-right: auto; }
.game-head h1 { font-size: 28px; line-height: 1.25; margin: 0 0 4px; letter-spacing: -.3px; }
.title-line { display: flex; align-items: center; flex-wrap: wrap; gap: 4px 12px; }
.single-tag { flex: none; margin-bottom: 4px; padding: 3px 10px; border-radius: 999px; background: var(--surface); color: var(--text-2); font-size: 12.5px; line-height: 1.4; white-space: nowrap; }
.meta { font-size: 13.5px; color: var(--muted); }
.actions { display: flex; flex-wrap: wrap; justify-content: flex-end; gap: 8px; }
.download { position: relative; }
.menu { position: absolute; right: 0; top: calc(100% + 6px); z-index: 10; min-width: 240px; padding: 6px; border-radius: var(--radius); background: var(--bg); box-shadow: 0 4px 16px rgba(0, 0, 0, .14); display: flex; flex-direction: column; }
.menu-item { display: block; padding: 10px 14px; border-radius: 10px; font-size: 14px; color: var(--text); text-decoration: none; white-space: nowrap; }
a.menu-item:hover { background: var(--surface); }
.menu-item.off { color: var(--muted); opacity: .6; cursor: default; }
.menu-note { padding: 6px 14px 8px; font-size: 12.5px; color: var(--muted); }
.publish-card, .head-note { max-width: 1100px; margin: 16px auto 0; }
.publish-card { position: relative; padding: 16px 52px 16px 20px; border-radius: var(--radius); background: var(--surface); font-size: 14px; color: var(--text-2); }
.publish-card p { margin: 0 0 10px; }
.hint-row { display: flex; align-items: flex-start; gap: 10px; }
.hint-row code { flex: 1; min-width: 0; padding: 8px 12px; border-radius: 10px; background: var(--bg); font-family: ui-monospace, Consolas, monospace; font-size: 13px; line-height: 1.6; color: var(--text); overflow-x: auto; white-space: pre-wrap; overflow-wrap: anywhere; }
.copy { height: 34px; padding: 0 16px; font-size: 13.5px; }
.site-link { display: inline-block; margin-top: 10px; color: var(--accent); text-decoration: none; }
.site-link:hover { text-decoration: underline; }
.close { position: absolute; top: 10px; right: 10px; width: 32px; height: 32px; border: 0; border-radius: 50%; background: transparent; color: var(--muted); font-size: 20px; line-height: 1; cursor: pointer; }
.close:hover { background: var(--surface-hi); }
.follow, .story, .project > .error-text { max-width: 1100px; margin-left: auto; margin-right: auto; }
.follow { margin-top: 20px; }
.live { color: var(--accent); font-size: 14px; white-space: nowrap; }
.mark-hint { max-width: 1100px; margin: 12px auto 0; font-size: 14px; color: var(--text-2); text-align: center; }
.marked-count { font-size: 13.5px; color: var(--muted); }
.story { margin-top: 40px; }
.story-head { display: flex; align-items: center; justify-content: space-between; gap: 16px; flex-wrap: wrap; margin-bottom: 20px; }
.story-head h2 { font-size: 20px; margin: 0 auto 0 0; }
.restore { height: 32px; padding: 0 16px; font-size: 13.5px; }
.story-note { margin: -8px 0 20px; font-size: 13.5px; }
.versions { display: flex; gap: 6px; flex-wrap: wrap; }
.retry { margin: 0 0 16px 44px; }
.advice { margin: 0 0 10px; font-size: 14px; color: var(--text-2); }
.retry-actions { display: flex; flex-wrap: wrap; gap: 8px; }
.retry .error-text { margin: 8px 0 0; }
.continue-note { margin: 8px 0 0; font-size: 13px; }
.page-error { max-width: 1100px; margin: 48px auto; padding: 0 24px; }
@media (max-width: 760px) {
  .game-head { flex-direction: column; align-items: stretch; gap: 12px; }
  .actions { justify-content: flex-start; }
  .menu { left: 0; right: auto; }
  .project { padding: 4px 16px 48px; }
}
</style>
