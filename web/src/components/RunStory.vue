<script setup lang="ts">
// A version's generation told as a short story (live while it runs). Everything an AI produced is rendered with
// {{ }} interpolation only: the page shares an origin with the API, so AI output must never become HTML.
import { computed, onUnmounted, ref, watch } from 'vue';
import type { RunEvent } from '../api/types';
import { buildStory, costLine, runCost } from '../story/story';
import EventFeed from './EventFeed.vue';

const props = defineProps<{
  events: RunEvent[]; previewBase: string | null; instruction: string; label: string; followUp?: boolean;
  /** The screenshot the player marked for this request, if any. */
  markupImage?: string | null;
  /** For a RESTORE run: the number of the version it brought back (the label already says it all). */
  restoredVersion?: number | null;
  /** For a run that kept a failed version's code ("接着修"): that version's number. */
  continuedVersion?: number | null;
  /** With continuedVersion: that version never finished its code, so this run wrote on from it ("接着写"). */
  continuedCode?: boolean;
  /** A single-agent (control group) run: its playtest only records. */
  single?: boolean;
}>();

const story = computed(() => buildStory(props.events,
  { previewBase: props.previewBase, followUp: props.followUp, restoredVersion: props.restoredVersion, single: props.single,
    continuedVersion: props.continuedVersion, continuedCode: props.continuedCode }));

// Time and tokens: the clock ticks while the version is still being made.
const now = ref(Date.now());
let tick: ReturnType<typeof setInterval> | null = null;
const live = computed(() => props.events.length > 0 && !story.value.finished);
watch(live, (on) => {
  if (tick) clearInterval(tick);
  now.value = Date.now();
  tick = on ? setInterval(() => { now.value = Date.now(); }, 1000) : null;
}, { immediate: true });
onUnmounted(() => { if (tick) clearInterval(tick); });
const cost = computed(() => costLine(runCost(props.events, now.value)));

const showNote = ref(false);
const showLog = ref(false);
</script>

<template>
  <ol class="feed" data-test="story">
    <li class="entry">
      <div class="who user">需</div>
      <div>
        <div class="entry-head"><span class="name">{{ label }}</span></div>
        <p v-if="restoredVersion == null" class="entry-text plain-text">{{ instruction }}</p>
        <p v-if="cost" class="cost" data-test="cost">{{ cost }}</p>
        <a v-if="markupImage" class="marked" :href="markupImage" target="_blank" rel="noopener" data-test="marked-shot">
          <img :src="markupImage" alt="圈出要改的地方" loading="lazy" />
        </a>
      </div>
    </li>

    <li v-for="e in story.entries" :key="e.key" class="entry" data-test="story-entry">
      <div class="who" :class="e.cls">{{ e.mono }}</div>
      <div>
        <div class="entry-head">
          <span class="name">{{ e.actor }}</span>
          <span v-if="e.running" class="live">进行中</span>
          <span v-else>{{ e.time }}</span>
        </div>
        <p v-for="(l, i) in e.lines" :key="i" class="entry-text plain-text" :class="{ bad: e.bad && i === 0 }">{{ l }}</p>
        <div v-for="(q, i) in e.quotes" :key="`q${i}`" class="quote">
          <span v-if="q.loc" class="loc">{{ q.loc }}</span>
          <p class="plain-text">{{ q.text }}</p>
        </div>
        <ul v-if="e.failures.length" class="failed">
          <li v-for="(f, i) in e.failures" :key="i">{{ f.text }}<span v-if="f.detail" class="plain-text">（{{ f.detail }}）</span></li>
        </ul>
        <p v-if="e.checks" class="checklist">{{ e.checks }}</p>
        <template v-if="e.ai">
          <p class="entry-text" :class="{ bad: e.ai.bad }" data-test="ai-lead">{{ e.ai.lead }}</p>
          <ul v-if="e.ai.items.length" class="ai-checks">
            <li v-for="(a, i) in e.ai.items" :key="i" :class="{ fail: !a.passed }" data-test="ai-assertion">{{ a.text }}</li>
          </ul>
          <div v-if="e.ai.shots.length" class="shots">
            <figure v-for="s in e.ai.shots" :key="s.src"><img :src="s.src" :alt="s.label" loading="lazy" /><figcaption>{{ s.label }}</figcaption></figure>
          </div>
        </template>
        <ul v-if="e.hints.length" class="ai-checks hint">
          <li v-for="(h, i) in e.hints" :key="i">{{ h }}</li>
        </ul>
        <p v-if="e.blocked" class="checklist" data-test="blocked">{{ e.blocked }}</p>
      </div>
    </li>

    <li v-if="story.finished && story.finished !== 'SUCCEEDED'" class="entry">
      <div class="who">·</div>
      <div>
        <div class="entry-head"><span class="name">{{ story.finished === 'CANCELLED' ? '已取消' : '生成失败' }}</span></div>
        <p v-if="story.reason" class="entry-text plain-text" :class="{ bad: story.finished === 'FAILED' }">{{ story.reason }}</p>
      </div>
    </li>

    <li v-if="story.note" class="entry">
      <div class="who claude">C</div>
      <div>
        <div class="entry-head"><span class="name">Claude</span><span>交付说明</span></div>
        <button type="button" class="pill plain more" @click="showNote = !showNote">{{ showNote ? '收起说明' : '查看 Claude 的说明' }}</button>
        <div v-if="showNote" class="note">{{ story.note }}</div>
      </div>
    </li>
  </ol>

  <!-- What the page offers at the end of the story (e.g. retrying a failed version). -->
  <slot />

  <div class="log">
    <button type="button" class="pill plain more" data-test="toggle-log" @click="showLog = !showLog">
      {{ showLog ? '收起完整日志' : `完整日志（${events.length} 条事件）` }}
    </button>
    <div v-if="showLog" class="log-body"><EventFeed :events="events" /></div>
  </div>
</template>

<style scoped>
.cost { margin: 4px 0 0; font-size: 12.5px; color: var(--muted); }
.marked { display: inline-block; margin-top: 10px; }
.marked img { display: block; max-width: min(100%, 360px); max-height: 240px; border-radius: 12px; background: #111; }
.more { height: 30px; padding: 0 12px 0 0; margin-top: 4px; }
.log { margin-top: 4px; padding-left: 44px; }
.log-body { margin-top: 8px; padding: 14px 16px; border-radius: var(--radius); background: var(--surface); max-height: 520px; overflow-y: auto; }
</style>
