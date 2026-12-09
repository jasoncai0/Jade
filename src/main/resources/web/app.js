'use strict';

const PHASES = [
  { id: 'intake', label: 'Intake', detail: 'Validate the task and prepare the run.' },
  { id: 'context', label: 'Context', detail: 'Load workspace state and the conversation budget.' },
  { id: 'skills', label: 'Skills', detail: 'Select relevant SKILL.md playbooks for the task.' },
  { id: 'plan', label: 'Plan', detail: 'Publish or update the execution plan.' },
  { id: 'model', label: 'Model', detail: 'Ask DeepSeek for the next tool call or final answer.' },
  { id: 'tools', label: 'Tools', detail: 'Execute filesystem, shell, compile, and run tools.' },
  { id: 'observe', label: 'Observe', detail: 'Turn tool output into the next observation.' },
  { id: 'verify', label: 'Verify', detail: 'Compile and run the actual artifacts.' },
  { id: 'compact', label: 'Compact', detail: 'Keep the transcript inside its context budget.' },
  { id: 'checkpoint', label: 'Checkpoint', detail: 'Persist the transcript and workspace snapshot.' }
];

const PHASE_LABEL = Object.fromEntries(PHASES.map((phase) => [phase.id, phase.label]));
const PHASE_DETAIL = Object.fromEntries(PHASES.map((phase) => [phase.id, phase.detail]));

const EVENT_TYPES = [
  'run.started', 'turn.started', 'phase', 'llm.request', 'assistant', 'assistant.delta',
  'tool.start', 'tool.end', 'usage', 'plan',
  'workspace', 'verification', 'compaction', 'permission.request', 'permission.resolved',
  'question.request', 'question.resolved',
  'loop.detected', 'budget.exceeded', 'reflection.requested', 'reflection.recorded', 'goal.review',
  'run.succeeded', 'run.failed',
  'run.cancelled', 'run.max_steps', 'run.finished'
];

const TERMINAL = new Set(['SUCCEEDED', 'FAILED', 'CANCELLED', 'MAX_STEPS', 'LOOP_DETECTED', 'BUDGET_EXCEEDED']);
const STATUS_TEXT = {
  QUEUED: 'queued',
  RUNNING: 'running',
  WAITING_APPROVAL: 'waiting for approval',
  WAITING_INPUT: 'needs your input',
  SUCCEEDED: 'succeeded',
  FAILED: 'failed',
  CANCELLED: 'cancelled',
  MAX_STEPS: 'max steps',
  LOOP_DETECTED: 'loop guard',
  BUDGET_EXCEEDED: 'token budget'
};

const state = {
  config: null,
  tools: [],
  skills: [],
  runs: [],
  selectedId: null,
  status: 'IDLE',
  es: null,
  selectionToken: 0,
  currentStep: 0,
  maxSteps: 0,
  visited: new Set(),
  activePhase: null,
  phaseDetail: '',
  timelineCount: 0,
  loadedEvents: 0,
  snapshot: null,
  toolNodes: new Map(),
  terminal: false,
  finishRendered: false,
  starting: false,
  startedAt: 0,
  finishedAt: 0,
  lastSeq: 0,
  live: null,
  elapsedTimer: null,
  fileTimer: null,
  toastTimer: null,
  usage: { promptTokens: 0, completionTokens: 0, totalTokens: 0 },
  verification: null,
  pendingPermission: null,
  pendingQuestion: null,
  traceOrder: 'asc',
  view: 'session',
  newTeamEnabled: false,
  oldestSeq: 0,
  hasEarlier: false,
  eventTotal: 0,
  prependingHistory: false,
  appendingHistory: false,
  replayingHistory: false,
  historyAnchorGroup: null,
  userTurn: 1,
  stepInTurn: 1,
  turnGroups: new Map(),
  turnOrder: [],
  lastFocused: null
};

const $ = (id) => document.getElementById(id);
const maxLabel = () => (state.maxSteps > 0 ? String(state.maxSteps) : '∞');
const el = (tag, className, text) => {
  const node = document.createElement(tag);
  if (className) node.className = className;
  if (text !== undefined && text !== null) node.textContent = String(text);
  return node;
};
async function api(path, options = {}) {
  const headers = { Accept: 'application/json' };
  if (options.body !== undefined) headers['Content-Type'] = 'application/json';
  const response = await fetch(path, { ...options, headers: { ...headers, ...(options.headers || {}) } });
  let payload;
  try {
    payload = await response.json();
  } catch (error) {
    throw new Error(`Server returned ${response.status} with a non-JSON response.`);
  }
  if (!response.ok || !payload || payload.code !== 0) {
    throw new Error(payload && payload.message ? payload.message : `Request failed (${response.status}).`);
  }
  return payload.data;
}

function normalizeStatus(status) {
  return String(status || 'QUEUED').toUpperCase();
}

function statusClass(status) {
  return normalizeStatus(status).toLowerCase();
}

function isTerminal(status) {
  return TERMINAL.has(normalizeStatus(status));
}

function syncTeamStartToggle() {
  const wrap = $('teamStartWrap');
  const toggle = $('teamStartToggle');
  if (!wrap || !toggle) return;
  const isNew = !state.selectedId;
  wrap.classList.toggle('hidden', !isNew);
  toggle.checked = isNew && state.newTeamEnabled;
  toggle.disabled = state.starting;
}

function syncStartButton() {
  const keyReady = Boolean(state.config && state.config.apiKeyConfigured);
  const status = normalizeStatus(state.status);
  const busy = Boolean(state.selectedId) && (status === 'RUNNING' || status === 'QUEUED'
    || status === 'WAITING_APPROVAL' || status === 'WAITING_INPUT');
  $('startBtn').disabled = state.starting || !keyReady || busy;
  if (!state.starting) {
    const label = $('startBtn').querySelector('span');
    if (label) {
      label.textContent = busy ? 'Agent running…' : state.selectedId ? 'Send follow-up' : 'Start agent';
    }
  }
}

function updateCharCount() {
  const length = $('taskInput').value.length;
  $('charCount').textContent = `${length.toLocaleString()} / 20,000`;
}

function setKeyState(config) {
  const pill = $('keyPill');
  const text = $('keyText');
  pill.classList.remove('ok', 'bad');
  if (config.apiKeyConfigured) {
    pill.classList.add('ok');
    text.textContent = 'key ready';
    $('keyWarning').classList.add('hidden');
  } else {
    pill.classList.add('bad');
    text.textContent = 'key missing';
    $('keyWarning').classList.remove('hidden');
  }
  syncStartButton();
}

function applyConfig(config) {
  state.config = config;
  const isDockerSandbox = config.sandboxBackend === 'docker' || config.sandbox === 'docker';
  const sandboxActive = isDockerSandbox || config.sandbox === 'workspace-write';
  $('sandboxBanner').classList.toggle('hidden', sandboxActive);
  if (!sandboxActive) {
    $('sandboxBannerText').textContent = (config.sandboxDescription || 'Commands can write outside the workspace.')
      + ' Set AGENT_SANDBOX=auto (macOS jail) or AGENT_SANDBOX_BACKEND=docker.';
  }
  $('modelPill').textContent = config.model || 'deepseek-chat';
  $('modelPill').title = config.baseUrl || '';
  $('emptyTools').textContent = config.toolCount ?? state.tools.length;
  $('emptySkills').textContent = config.skillCount ?? state.skills.length;
  const mcp = config.mcp || {};
  $('mcpMode').textContent = mcp.configured
    ? `${mcp.serverCount || 0} server${(mcp.serverCount || 0) === 1 ? '' : 's'} · ${mcp.toolCount || 0} tools`
    : 'off';
  const memory = config.memory || {};
  $('memoryMode').textContent = memory.available
    ? `${memory.provider || 'mem0'} · ${memory.mode || 'on'}`
    : memory.mode && memory.mode !== 'off' ? 'unavailable' : 'off';
  setKeyState(config);
  if (!$('runView').classList.contains('hidden')) return;
  if (config.maxSteps !== undefined) {
    state.maxSteps = Number(config.maxSteps) || 0;
    $('runTurn').textContent = `0 / ${maxLabel()}`;
  }
  const budget = Number(config.tokenBudget) || 0;
  $('budgetMode').textContent = budget > 0 ? `${budget.toLocaleString()} tokens` : 'unlimited';
}

function toast(message, isError = false) {
  const node = $('toast');
  node.textContent = message;
  node.classList.toggle('error', isError);
  node.classList.remove('hidden');
  clearTimeout(state.toastTimer);
  state.toastTimer = setTimeout(() => node.classList.add('hidden'), 4800);
}

function shortId(id) {
  return id || '';
}

function timeLabel(timestamp) {
  if (!timestamp) return '';
  return new Date(timestamp).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit', second: '2-digit' });
}

function formatElapsed(milliseconds) {
  const total = Math.max(0, Math.floor(milliseconds / 1000));
  const minutes = Math.floor(total / 60);
  const seconds = total % 60;
  return `${String(minutes).padStart(2, '0')}:${String(seconds).padStart(2, '0')}`;
}

function formatSize(bytes) {
  if (bytes === null || bytes === undefined) return '';
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
}

function formatDuration(milliseconds) {
  if (milliseconds === null || milliseconds === undefined) return '';
  if (milliseconds < 1000) return `${milliseconds} ms`;
  return `${(milliseconds / 1000).toFixed(1)} s`;
}

function truncate(value, max = 110) {
  const text = String(value ?? '');
  return text.length > max ? `${text.slice(0, max - 1)}…` : text;
}

/* ------------------------------------------------------------------ runs */

async function loadInitial() {
  const initialToken = state.selectionToken;
  const config = await api('/api/config');
  applyConfig(config);
  const [runs, tools, skills] = await Promise.all([
    api('/api/runs'),
    api('/api/tools').catch(() => []),
    api('/api/skills').catch(() => [])
  ]);
  state.runs = Array.isArray(runs) ? runs : [];
  state.tools = Array.isArray(tools) ? tools : [];
  state.skills = Array.isArray(skills) ? skills : [];
  $('emptyTools').textContent = config.toolCount ?? state.tools.length;
  $('emptySkills').textContent = config.skillCount ?? state.skills.length;
  renderRunList();
  if (initialToken !== state.selectionToken) return;
  if (state.runs.length > 0) {
    selectRun(state.runs[0].id);
  } else {
    showEmpty();
  }
}

async function refreshRuns() {
  try {
    const runs = await api('/api/runs');
    if (Array.isArray(runs)) {
      state.runs = runs;
      renderRunList();
    }
  } catch (error) {
    // A background poll must not interrupt the active view.
  }
}

function showEmpty() {
  $('runView').classList.add('hidden');
  $('emptyState').classList.remove('hidden');
  $('cancelBtn').hidden = true;
  setStreamState(null);
  state.toolNodes.clear();
  state.verification = null;
  state.currentStep = 0;
  state.usage = { promptTokens: 0, completionTokens: 0, totalTokens: 0 };
  setView('session');
  syncTeamStartToggle();
  clearTimeline();
  state.loadedEvents = 0;
  state.hasEarlier = false;
  state.eventTotal = 0;
  updateHistoryBar();
  renderPlan([]);
  renderFiles([]);
  renderUsage();
  $('statTurns').textContent = '0';
  renderVerificationPending();
  $('artifactLine').classList.add('hidden');
  state.status = 'IDLE';
  hideQuestionCard();
  syncStartButton();
}

function renderRunList() {
  const list = $('runList');
  list.replaceChildren();
  const runs = [...state.runs].sort((a, b) => (b.startedAt || 0) - (a.startedAt || 0));
  $('runCount').textContent = String(runs.length);
  if (runs.length === 0) {
    list.appendChild(el('p', 'empty-note', 'No saved sessions yet. Start one above; it will survive a restart.'));
    return;
  }
  for (const run of runs) {
    const status = normalizeStatus(run.status);
    const button = el('button', `run-item${run.id === state.selectedId ? ' active' : ''}`);
    button.type = 'button';
    button.title = run.task || run.id;
    const task = el('span', 'run-item-task', run.task || '(untitled task)');
    const meta = el('span', 'run-item-meta');
    const id = el('span', 'run-item-id', shortId(run.id));
    const chip = el('span', `mini-status ${statusClass(status)}`, STATUS_TEXT[status] || status.toLowerCase());
    meta.append(id, chip);
    if (run.parentRunId) meta.append(el('span', 'mini-status', 'fork'));
    button.append(task, meta);
    button.addEventListener('click', () => selectRun(run.id));
    list.appendChild(button);
  }
}

async function selectRun(id) {
  if (!id) return;
  const token = ++state.selectionToken;
  stopStream();
  stopTimer();
  state.selectedId = id;
  state.toolNodes.clear();
  state.visited.clear();
  state.currentStep = 0;
  state.activePhase = null;
  state.phaseDetail = '';
  state.timelineCount = 0;
  state.loadedEvents = 0;
  state.hasEarlier = false;
  state.eventTotal = 0;
  state.terminal = false;
  state.finishRendered = false;
  state.startedAt = 0;
  state.finishedAt = 0;
  state.lastSeq = 0;
  state.usage = { promptTokens: 0, completionTokens: 0, totalTokens: 0 };
  state.verification = null;
  state.pendingPermission = null;
  hidePermissionCard();
  setView('session');
  syncTeamStartToggle();
  clearTimeline();
  renderPlan([]);
  renderFiles([]);
  renderUsage();
  renderVerificationPending();
  $('artifactLine').classList.add('hidden');
  $('emptyState').classList.add('hidden');
  $('runView').classList.remove('hidden');
  syncTeamStartToggle();
  $('runStatus').className = 'status-badge';
  $('runStatusText').textContent = 'loading';
  $('runTask').textContent = 'Loading run…';
  $('runId').textContent = id;
  $('runWorkspace').textContent = '—';
  $('runTurn').textContent = `0 / ${maxLabel()}`;
  $('runElapsed').textContent = '00:00';
  $('streamState').className = 'stream-state';
  $('streamState').textContent = 'connecting';
  $('cancelBtn').hidden = true;
  renderPhases();
  renderRunList();

  try {
    const snapshot = await api(`/api/runs/${encodeURIComponent(id)}`);
    if (token !== state.selectionToken) return;
    applySnapshot(snapshot, true);
    await loadHistory(id, token, snapshot);
    if (token !== state.selectionToken) return;
    if (!state.terminal) connect(id, state.lastSeq);
    else setStreamState('closed');
    loadFiles();
    loadPendingPermission(id);
    loadPendingQuestion(id);
    syncStartButton();
  } catch (error) {
    if (token !== state.selectionToken) return;
    toast(error.message, true);
    showEmpty();
  }
}


async function loadHistory(id, token, snapshot) {
  try {
    const page = await api(`/api/runs/${encodeURIComponent(id)}/history?limit=150&compact=1`);
    if (token !== state.selectionToken) return;
    clearTimeline();
    state.timelineCount = 0;
    state.loadedEvents = 0;
    state.prependingHistory = false;
    state.appendingHistory = false;
    state.replayingHistory = true;
    for (const event of page.events || []) {
      handleEvent(event.type, event.data || {}, event.timestamp, event.seq);
    }
    state.replayingHistory = false;
    state.lastSeq = Number(page.lastSeq || 0);
    state.loadedEvents = (page.events || []).length;
    state.oldestSeq = Number(page.nextBefore || 0);
    state.hasEarlier = Boolean(page.hasMore);
    state.eventTotal = Number(page.eventCount || 0);
    applySnapshot(snapshot, true);
    updateHistoryBar();
  } catch (error) {
    state.lastSeq = 0;
    state.hasEarlier = false;
    state.loadedEvents = 0;
    state.eventTotal = 0;
    updateHistoryBar();
    console.error('Cannot load bounded history', error);
  }
}

function updateHistoryBar() {
  const bar = $('historyBar');
  if (!bar) return;
  const visible = state.hasEarlier;
  bar.hidden = !visible;
  const btn = $('loadEarlierBtn');
  if (btn) btn.disabled = !state.hasEarlier;
  const count = $('historyCount');
  if (count) count.textContent = state.eventTotal
    ? `${state.loadedEvents.toLocaleString()} of ${state.eventTotal.toLocaleString()} events loaded`
    : '';
}

async function loadEarlier() {
  if (!state.hasEarlier || !state.selectedId) return;
  const id = state.selectedId;
  const token = state.selectionToken;
  const btn = $('loadEarlierBtn');
  if (btn) btn.disabled = true;
  const timeline = $('timeline');
  const anchor = timeline.scrollHeight - timeline.scrollTop;
  try {
    const page = await api(`/api/runs/${encodeURIComponent(id)}/history?before=${state.oldestSeq}&limit=150&compact=1`);
    if (token !== state.selectionToken) return;
    const events = page.events || [];
    const timeline = $('timeline');
    state.replayingHistory = true;
    state.prependingHistory = state.traceOrder === 'asc';
    state.appendingHistory = state.traceOrder === 'desc';
    state.historyAnchorGroup = state.prependingHistory ? timeline.firstElementChild : null;
    state.userTurn = 0;
    state.stepInTurn = 1;
    for (const event of events) {
      handleEvent(event.type, event.data || {}, event.timestamp, event.seq);
    }
    state.historyAnchorGroup = null;
    state.prependingHistory = false;
    state.appendingHistory = false;
    state.replayingHistory = false;
    state.loadedEvents += events.length;
    if (state.snapshot) applySnapshot(state.snapshot, true);
    if (state.terminal) setStreamState('closed');
    state.oldestSeq = Number(page.nextBefore || state.oldestSeq);
    state.hasEarlier = Boolean(page.hasMore);
    state.eventTotal = Number(page.eventCount || state.eventTotal);
    timeline.scrollTop = timeline.scrollHeight - anchor;
    updateHistoryBar();
  } catch (error) {
    toast(error.message, true);
  } finally {
    if (btn) btn.disabled = !state.hasEarlier;
  }
}

function applySnapshot(snapshot, initial = false) {
  if (!snapshot) return;
  state.snapshot = snapshot;
  const status = normalizeStatus(snapshot.status);
  state.status = status;
  state.startedAt = snapshot.startedAt || state.startedAt;
  state.finishedAt = snapshot.finishedAt || 0;
  state.maxSteps = Number(snapshot.maxSteps ?? state.maxSteps) || 0;
  state.terminal = isTerminal(status);

  $('runTask').textContent = snapshot.task || '(untitled task)';
  $('runTask').title = snapshot.task || '';
  $('runId').textContent = snapshot.id || '';
  $('runWorkspace').textContent = snapshot.workspace || '—';
  $('runTurn').textContent = `${snapshot.step || 0} / ${maxLabel()}`;
  $('turnReadout').textContent = `Turn ${snapshot.step || 0} / ${maxLabel()}`;
  if (snapshot.step && snapshot.step > state.currentStep) {
    state.currentStep = snapshot.step;
  }
  if (initial && snapshot.phase) {
    state.activePhase = snapshot.phase;
    state.phaseDetail = snapshot.phaseLabel ? `${snapshot.phaseLabel} — ${snapshot.step || 0}` : '';
  }
  setRunStatus(status);
  renderPlan(snapshot.plan || []);
  renderUsage(snapshot.usage || state.usage);
  if (initial) {
    state.verification = null;
    renderVerificationSnapshot(snapshot.verification);
  }
  if (snapshot.transcriptPath) {
    $('artifactLine').classList.remove('hidden');
    $('artifactPath').textContent = snapshot.transcriptPath;
  } else if (initial) {
    $('artifactLine').classList.add('hidden');
  }
  renderPhases();
  renderPhaseDetail();
  updateElapsed();
  if (state.terminal) stopTimer();
  if (state.terminal && initial) {
    $('streamState').className = 'stream-state';
    $('streamState').textContent = 'replaying';
  }
}

function setRunStatus(status) {
  const normalized = normalizeStatus(status);
  state.status = normalized;
  const badge = $('runStatus');
  badge.className = `status-badge ${statusClass(normalized)}`;
  $('runStatusText').textContent = STATUS_TEXT[normalized] || normalized.toLowerCase();
  const active = normalized === 'RUNNING' || normalized === 'QUEUED'
    || normalized === 'WAITING_APPROVAL' || normalized === 'WAITING_INPUT';
  $('cancelBtn').hidden = !active;
  $('forkBtn').hidden = !isTerminal(normalized);
  $('telemetryLive').classList.toggle('on', normalized === 'RUNNING');
  if (normalized === 'RUNNING') {
    startTimer();
  } else if (isTerminal(normalized)) {
    stopTimer();
  }
  syncStartButton();
}

/* ------------------------------------------------------------------ plan / files / telemetry */

function renderPlan(plan) {
  const list = $('planList');
  list.replaceChildren();
  const items = Array.isArray(plan) ? plan : [];
  $('planCount').textContent = String(items.length);
  if (items.length === 0) {
    const note = el('li', 'empty-note', 'The agent will publish its plan here.');
    list.appendChild(note);
    return;
  }
  items.forEach((item, index) => {
    const status = String(item.status || 'pending').toLowerCase();
    const li = el('li', `plan-item ${status}`);
    const mark = el('span', 'plan-mark', status === 'completed' ? '✓' : status === 'in_progress' ? '·' : String(index + 1).padStart(2, '0'));
    const text = el('span', 'plan-text', item.step || '');
    li.append(mark, text);
    list.appendChild(li);
  });
}

async function loadFiles() {
  const id = state.selectedId;
  if (!id) return;
  try {
    const files = await api(`/api/runs/${encodeURIComponent(id)}/files`);
    if (id !== state.selectedId) return;
    renderFiles(Array.isArray(files) ? files : []);
  } catch (error) {
    // Workspace may be empty or the run may have just started; the next event retries.
  }
}

function scheduleFileRefresh() {
  clearTimeout(state.fileTimer);
  state.fileTimer = setTimeout(loadFiles, 450);
}

function renderFiles(files) {
  const list = $('fileList');
  list.replaceChildren();
  const entries = (Array.isArray(files) ? files : []).filter((file) => !file.directory);
  $('fileCount').textContent = String(entries.length);
  if (entries.length === 0) {
    list.appendChild(el('p', 'empty-note', 'No files yet.'));
    return;
  }
  for (const file of entries) {
    const button = el('button', 'file-item');
    button.type = 'button';
    button.title = file.path;
    const ext = file.path.includes('.') ? file.path.split('.').pop().toLowerCase() : '';
    const glyph = el('span', 'file-glyph',
      ext === 'java' ? 'J'
        : ext === 'py' ? 'PY'
          : ext === 'js' ? 'JS'
            : ext === 'go' ? 'GO'
            : ext === 'md' ? 'M'
              : ext === 'json' ? '{}'
                : ext === 'xml' ? '<>'
                  : 'TXT');
    const path = el('span', 'file-path', file.path);
    const size = el('span', 'file-size', formatSize(file.size));
    button.append(glyph, path, size);
    button.addEventListener('click', () => openFile(file.path));
    list.appendChild(button);
  }
}

function renderUsage(usage) {
  const value = usage || state.usage;
  state.usage = {
    promptTokens: Number(value.promptTokens || 0),
    completionTokens: Number(value.completionTokens || 0),
    totalTokens: Number(value.totalTokens || 0)
  };
  $('statPrompt').textContent = state.usage.promptTokens.toLocaleString();
  $('statCompletion').textContent = state.usage.completionTokens.toLocaleString();
  $('statTotal').textContent = state.usage.totalTokens.toLocaleString();
  $('statTurns').textContent = String(state.currentStep || 0);
}

function renderVerificationPanel(ok, skipped, summary, command) {
  const panel = $('verifyPanel');
  panel.replaceChildren();
  const line = el('div', 'verify-line');
  let mark;
  let label;
  if (skipped) {
    panel.className = 'verify-panel';
    mark = el('span', 'verify-mark pending', '–');
    label = 'Verification skipped';
  } else if (ok) {
    panel.className = 'verify-panel ok';
    mark = el('span', 'verify-mark', '✓');
    label = 'Build verified';
  } else {
    panel.className = 'verify-panel fail';
    mark = el('span', 'verify-mark', '×');
    label = 'Verification failed';
  }
  line.append(mark, el('span', null, label));
  panel.appendChild(line);
  panel.appendChild(el('p', null, summary || 'The verification gate runs after source edits.'));
  if (command) {
    const commandLine = el('p', 'verify-command', truncate(command, 180));
    panel.appendChild(commandLine);
  }
}

function renderVerificationPending() {
  const panel = $('verifyPanel');
  panel.className = 'verify-panel';
  panel.replaceChildren();
  const line = el('div', 'verify-line');
  line.append(el('span', 'verify-mark pending', '○'), el('span', null, 'Not verified yet'));
  panel.appendChild(line);
  panel.appendChild(el('p', null, 'Auto-verify runs after source edits. A failed build goes back to the model.'));
}

function renderVerificationSnapshot(summary) {
  if (!summary) {
    renderVerificationPending();
    return;
  }
  const panel = $('verifyPanel');
  panel.className = 'verify-panel';
  panel.replaceChildren();
  const line = el('div', 'verify-line');
  line.append(el('span', 'verify-mark pending', '·'), el('span', null, 'Verification gate'));
  panel.appendChild(line);
  panel.appendChild(el('p', null, summary));
}

/* ------------------------------------------------------------------ phase rail */

function renderPhases() {
  const grid = $('phaseGrid');
  grid.replaceChildren();
  for (const phase of PHASES) {
    const cell = el('div', 'phase-cell');
    cell.title = phase.detail;
    if (phase.id === state.activePhase) cell.classList.add('active');
    else if (state.visited.has(phase.id)) cell.classList.add('done');
    const index = el('span', 'phase-index', String(PHASES.indexOf(phase) + 1).padStart(2, '0'));
    const name = el('span', 'phase-name', phase.label);
    const dot = el('span', 'phase-state');
    cell.append(index, name, dot);
    grid.appendChild(cell);
  }
  $('runTurn').textContent = `${state.currentStep || 0} / ${maxLabel()}`;
  $('turnReadout').textContent = `Turn ${state.currentStep || 0} / ${maxLabel()}`;
  $('statTurns').textContent = String(state.currentStep || 0);
}

function renderPhaseDetail() {
  const detail = $('phaseDetail');
  const label = $('phaseDetail').querySelector('.phase-detail-label');
  detail.classList.toggle('active', Boolean(state.activePhase));
  if (state.activePhase) {
    label.textContent = PHASE_LABEL[state.activePhase] || state.activePhase;
    $('phaseDetailText').textContent = state.phaseDetail || PHASE_DETAIL[state.activePhase] || 'Working…';
  } else {
    label.textContent = 'waiting';
    $('phaseDetailText').textContent = 'The agent has not started yet.';
  }
}

/* ------------------------------------------------------------------ event stream */

function setStreamState(value) {
  const node = $('streamState');
  node.className = 'stream-state';
  if (!value) {
    node.textContent = 'idle';
    return;
  }
  if (value === 'live') {
    node.classList.add('connected');
    node.textContent = 'live';
  } else if (value === 'closed') {
    node.classList.add('closed');
    node.textContent = 'closed';
  } else if (value === 'error') {
    node.classList.add('error');
    node.textContent = 'reconnecting';
  } else {
    node.textContent = value;
  }
}

function connect(id, after = 0) {
  stopStream();
  state.lastSeq = after;
  const suffix = after > 0 ? `?after=${after}` : '';
  const es = new EventSource(`/api/runs/${encodeURIComponent(id)}/events${suffix}`);
  state.es = es;
  setStreamState('connecting');

  for (const type of EVENT_TYPES) {
    es.addEventListener(type, (event) => {
      if (state.es !== es) return;
      try {
        const payload = JSON.parse(event.data);
        state.lastSeq = Number(payload.seq || state.lastSeq || 0);
        handleEvent(payload.type || type, payload.data || {}, payload.timestamp, payload.seq);
      } catch (error) {
        console.error('Cannot parse event', error);
      }
    });
  }

  es.addEventListener('stream_end', () => {
    if (state.es !== es) return;
    setStreamState('closed');
    es.close();
    state.es = null;
    if (!state.terminal) {
      syncSnapshot();
    }
  });

  es.onopen = () => {
    if (state.es !== es) return;
    setStreamState('live');
  };

  es.onerror = () => {
    if (state.es !== es) return;
    if (state.terminal) {
      setStreamState('closed');
      es.close();
      state.es = null;
    } else {
      setStreamState('error');
    }
  };
}

function stopStream() {
  clearLive();
  if (state.es) {
    const es = state.es;
    state.es = null;
    es.close();
  }
}

/**
 * Streaming bubble: plain text, appended per delta, thrown away once the
 * durable assistant event lands with the authoritative content.
 */
function appendLiveDelta(data, timestamp) {
  const text = data && typeof data.text === 'string' ? data.text : '';
  if (!text || state.terminal) return;
  if (!state.live) {
    const { entry } = traceEntry('assistant', timestamp);
    entry.classList.add('assistant-live-entry');
    const body = el('div', 'assistant-text live');
    entry.appendChild(body);
    state.live = { entry, body };
  }
  state.live.body.textContent += text;
  scrollTimeline();
}

function clearLive() {
  if (!state.live) return;
  const entry = state.live.entry;
  if (entry && entry.parentNode) entry.remove();
  state.live = null;
}

async function syncSnapshot() {
  const id = state.selectedId;
  if (!id) return;
  try {
    const snapshot = await api(`/api/runs/${encodeURIComponent(id)}`);
    if (id === state.selectedId) {
      applySnapshot(snapshot, false);
      if (state.terminal) finalizeRun(snapshot);
    }
  } catch (error) {
    toast(error.message, true);
  }
}

function handleEvent(type, data, timestamp, seq = 0) {
  switch (type) {
    case 'run.started':
      if (data.snapshot) applySnapshot(data.snapshot, true);
      break;

    case 'turn.started':
      beginFollowUpTurn(data, timestamp);
      break;

    case 'phase': {
      const step = Number(data.step || 0);
      if (step > 0 && step !== state.stepInTurn) {
        state.stepInTurn = step;
        autoCollapseOlderTurns();
      }
      if (step !== state.currentStep) {
        state.currentStep = step;
        state.visited.clear();
      }
      if (data.maxSteps !== undefined) state.maxSteps = Number(data.maxSteps) || 0;
      if (data.phase) {
        state.activePhase = data.phase;
        state.visited.add(data.phase);
      }
      state.phaseDetail = data.detail || '';
      setRunStatus('RUNNING');
      renderPhases();
      renderPhaseDetail();
      renderUsage();
      break;
    }

    case 'assistant':
      clearLive();
      addAssistant(data, timestamp);
      break;

    case 'assistant.delta':
      appendLiveDelta(data, timestamp);
      break;

    case 'llm.request':
      addLlmRequest(data, timestamp, seq);
      break;

    case 'tool.start':
      addToolStart(data, timestamp);
      break;

    case 'tool.end':
      addToolEnd(data, timestamp);
      scheduleFileRefresh();
      break;

    case 'usage':
      if (data.usage) renderUsage(data.usage);
      break;

    case 'plan':
      renderPlan(data.plan || []);
      break;

    case 'workspace':
      scheduleFileRefresh();
      break;

    case 'verification':
      state.verification = data;
      renderVerificationPanel(
        Boolean(data.ok),
        Boolean(data.skipped),
        data.summary || '',
        data.command || ''
      );
      addVerification(data, timestamp);
      break;

    case 'compaction':
      addCompaction(data, timestamp);
      break;

    case 'reflection.requested':
      addReflection(data, timestamp, false);
      break;

    case 'reflection.recorded':
      addReflection(data, timestamp, true);
      break;

    case 'permission.request':
      if (!state.replayingHistory) showPermissionCard(data);
      break;

    case 'permission.resolved':
      hidePermissionCard();
      addPermissionResolved(data, timestamp);
      break;

    case 'question.request':
      if (!state.replayingHistory) showQuestionCard(data);
      break;

    case 'question.resolved':
      hideQuestionCard();
      addQuestionResolved(data, timestamp);
      break;

    case 'goal.review':
      addGoalReview(data, timestamp);
      break;

    case 'run.succeeded':
      setRunStatus('SUCCEEDED');
      break;

    case 'run.failed':
      setRunStatus('FAILED');
      break;

    case 'run.cancelled':
      setRunStatus('CANCELLED');
      break;

    case 'run.max_steps':
      setRunStatus('MAX_STEPS');
      break;

    case 'loop.detected':
      setRunStatus('LOOP_DETECTED');
      break;

    case 'budget.exceeded':
      setRunStatus('BUDGET_EXCEEDED');
      break;

    case 'run.finished':
      if (data.snapshot) {
        finalizeRun(data.snapshot);
      }
      break;

    default:
      break;
  }
}

function beginFollowUpTurn(data, timestamp) {
  clearLive();
  hideQuestionCard();
  state.terminal = false;
  state.finishRendered = false;
  state.visited.clear();
  state.currentStep = 0;
  state.userTurn += 1;
  state.stepInTurn = 1;
  autoCollapseOlderTurns();
  state.activePhase = null;
  state.phaseDetail = '';
  state.verification = null;
  if (data.snapshot) applySnapshot(data.snapshot, false);
  setRunStatus('RUNNING');
  renderVerificationPending();
  addUserMessage(data.message || 'Follow-up', timestamp);
  renderPhases();
  renderPhaseDetail();
  setView('session');
  if (!state.startedAt) state.startedAt = timestamp || Date.now();
  startTimer();
}

function addUserMessage(message, timestamp) {
  const { entry } = traceEntry('user', timestamp);
  const label = el('div', 'user-label', 'you');
  const body = el('div', 'user-text');
  renderMarkdown(body, String(message || ''));
  entry.append(label, body);
  scrollTimeline(true);
}

function permissionValue(data, key) {
  const value = data && data[key];
  return value === undefined || value === null ? '' : String(value);
}

function showPermissionCard(data) {
  hidePermissionCard();
  state.pendingPermission = data;
  state.status = 'WAITING_APPROVAL';
  setRunStatus('WAITING_APPROVAL');
  const card = el('div', 'permission-card');
  card.id = 'permissionCard';
  card.setAttribute('role', 'dialog');
  card.setAttribute('aria-live', 'assertive');
  const head = el('div', 'permission-head');
  head.append(el('span', 'permission-eyebrow', 'APPROVAL REQUIRED'));
  head.append(el('span', `permission-risk ${permissionValue(data, 'risk')}`, permissionValue(data, 'risk')));
  card.appendChild(head);
  card.appendChild(el('h4', null, permissionValue(data, 'summary')));
  const meta = el('div', 'permission-meta');
  meta.append(el('span', null, permissionValue(data, 'kind')));
  const target = permissionValue(data, 'target');
  if (target) meta.append(el('span', null, target));
  card.appendChild(meta);
  const detail = permissionValue(data, 'detail');
  if (detail) {
    const pre = el('pre', 'permission-detail');
    pre.textContent = detail;
    card.appendChild(pre);
  }
  card.appendChild(el('p', 'permission-expiry', 'Waiting for your decision. This request expires in 5 minutes.'));
  const actions = el('div', 'permission-actions');
  const deny = el('button', 'permission-btn deny', 'Deny');
  deny.type = 'button';
  deny.addEventListener('click', () => respondPermission('deny', 'once'));
  const once = el('button', 'permission-btn', 'Allow once');
  once.type = 'button';
  once.addEventListener('click', () => respondPermission('allow', 'once'));
  const session = el('button', 'permission-btn primary', 'Allow for session');
  session.type = 'button';
  session.addEventListener('click', () => respondPermission('allow', 'session'));
  actions.append(deny, once, session);
  card.appendChild(actions);
  document.body.appendChild(card);
  syncStartButton();
}

function hidePermissionCard() {
  const card = $('permissionCard');
  if (card) card.remove();
  state.pendingPermission = null;
}

async function respondPermission(decision, scope) {
  const request = state.pendingPermission;
  const id = state.selectedId;
  if (!request || !id) return;
  const card = $('permissionCard');
  if (card) card.querySelectorAll('button').forEach((button) => { button.disabled = true; });
  try {
    await api(`/api/runs/${encodeURIComponent(id)}/permissions/${encodeURIComponent(request.id)}`, {
      method: 'POST',
      body: JSON.stringify({ decision, scope })
    });
    hidePermissionCard();
    if (!state.terminal) setRunStatus('RUNNING');
    toast(decision === 'allow' ? 'Permission granted.' : 'Permission denied.');
  } catch (error) {
    if (card) card.querySelectorAll('button').forEach((button) => { button.disabled = false; });
    toast(error.message, true);
  }
}

async function loadPendingPermission(id) {
  try {
    const data = await api(`/api/runs/${encodeURIComponent(id)}/permissions`);
    const pending = Array.isArray(data.pending) ? data.pending[0] : null;
    if (pending && id === state.selectedId) {
      showPermissionCard(pending);
    }
  } catch (error) {
    // A restored session has no pending requests; ignore.
  }
}


function questionValue(data, key) {
  const value = data && data[key];
  return value === undefined || value === null ? '' : String(value);
}

function showQuestionCard(data) {
  hideQuestionCard();
  state.pendingQuestion = data;
  state.status = 'WAITING_INPUT';
  setRunStatus('WAITING_INPUT');
  const mode = questionValue(data, 'mode') || 'single';
  const card = el('div', 'permission-card question-card');
  card.id = 'questionCard';
  card.setAttribute('role', 'dialog');
  card.setAttribute('aria-live', 'assertive');
  const head = el('div', 'permission-head');
  head.append(el('span', 'permission-eyebrow', 'DECISION NEEDED'));
  head.append(el('span', 'permission-risk medium', mode.toUpperCase()));
  card.appendChild(head);
  card.appendChild(el('h4', null, questionValue(data, 'question')));
  const detail = questionValue(data, 'detail');
  if (detail) {
    card.appendChild(el('p', 'question-detail', detail));
  }
  const options = Array.isArray(data.options) ? data.options : [];
  const body = el('div', 'question-options');
  if (mode === 'text') {
    const input = el('textarea', 'question-input');
    input.id = 'questionText';
    input.rows = 4;
    input.placeholder = 'Type your decision…';
    body.appendChild(input);
  } else {
    for (const option of options) {
      const label = el('label', 'question-option');
      const input = el('input');
      input.type = mode === 'multiple' ? 'checkbox' : 'radio';
      input.name = 'jadeQuestion';
      input.value = questionValue(option, 'id');
      const text = el('span', null, questionValue(option, 'label'));
      label.append(input, text);
      body.appendChild(label);
    }
  }
  card.appendChild(body);
  const actions = el('div', 'permission-actions');
  const submit = el('button', 'permission-btn primary', 'Submit decision');
  submit.type = 'button';
  submit.addEventListener('click', () => respondQuestion(mode));
  actions.appendChild(submit);
  card.appendChild(actions);
  document.body.appendChild(card);
  syncStartButton();
}

function hideQuestionCard() {
  const card = $('questionCard');
  if (card) card.remove();
  state.pendingQuestion = null;
}

async function respondQuestion(mode) {
  const request = state.pendingQuestion;
  const runId = state.selectedId;
  const card = $('questionCard');
  if (!request || !runId || !card) return;
  const selected = Array.from(card.querySelectorAll('input:checked')).map((input) => input.value);
  const text = card.querySelector('#questionText')?.value.trim() || '';
  if (mode === 'text' && !text) {
    toast('Type an answer before submitting.', true);
    return;
  }
  if (mode !== 'text' && selected.length === 0) {
    toast('Select at least one option.', true);
    return;
  }
  card.querySelectorAll('button, input, textarea').forEach((node) => { node.disabled = true; });
  try {
    await api(`/api/runs/${encodeURIComponent(runId)}/questions/${encodeURIComponent(request.id)}`, {
      method: 'POST',
      body: JSON.stringify({ selected, text })
    });
    hideQuestionCard();
    if (!state.terminal) setRunStatus('RUNNING');
    toast('Decision sent. The agent is continuing.');
  } catch (error) {
    card.querySelectorAll('button, input, textarea').forEach((node) => { node.disabled = false; });
    toast(error.message, true);
  }
}

async function loadPendingQuestion(id) {
  try {
    const data = await api(`/api/runs/${encodeURIComponent(id)}/questions`);
    const pending = Array.isArray(data.pending) ? data.pending[0] : null;
    if (pending && id === state.selectedId) {
      showQuestionCard(pending);
    } else {
      hideQuestionCard();
    }
  } catch (error) {
    // A restored session has no pending requests; ignore.
  }
}

function addQuestionResolved(data, timestamp) {
  const { entry } = traceEntry('question', timestamp);
  const body = el('div', 'question-resolved');
  const selected = Array.isArray(data.selected) ? data.selected : [];
  const text = questionValue(data, 'text');
  if (text) {
    body.textContent = `answer: ${text}`;
  } else if (selected.length > 0) {
    body.textContent = `selected: ${selected.join(', ')}`;
  } else {
    body.textContent = data.timedOut ? 'no answer (timed out)' : 'no answer';
  }
  entry.appendChild(body);
  scrollTimeline(true);
}

function addPermissionResolved(data, timestamp) {
  const { entry } = traceEntry('permission', timestamp);
  const body = el('div', 'permission-resolved');
  body.textContent = `${permissionValue(data, 'decision')} · ${permissionValue(data, 'scope')} · ${permissionValue(data, 'reason')}`;
  entry.appendChild(body);
  scrollTimeline(true);
}

function finalizeRun(snapshot) {
  clearLive();
  hideQuestionCard();
  applySnapshot(snapshot, false);
  state.terminal = true;
  state.finishedAt = snapshot.finishedAt || Date.now();
  stopTimer();
  updateElapsed();
  if (!state.finishRendered) {
    addFinish(snapshot);
    state.finishRendered = true;
  }
  state.runs = state.runs.map((run) => (run.id === snapshot.id ? { ...run, ...snapshot } : run));
  renderRunList();
  // The session log stays open after a turn so a follow-up can reuse this SSE
  // connection. Only a closing server emits stream_end.
  if (state.es) setStreamState('live');
  syncStartButton();
}

/* ------------------------------------------------------------------ timeline */

function clearTimeline() {
  const timeline = $('timeline');
  timeline.replaceChildren();
  state.userTurn = 1;
  state.stepInTurn = 1;
  state.turnGroups.clear();
  state.turnOrder = [];
  state.historyAnchorGroup = null;
  const empty = el('div', 'timeline-empty');
  empty.id = 'timelineEmpty';
  empty.append(el('span', 'scanner'), document.createTextNode('Waiting for the first event…'));
  timeline.appendChild(empty);
  $('traceCount').textContent = '0';
  syncTraceToggleAllButton();
}

function ensureTimelineReady() {
  const empty = $('timelineEmpty');
  if (empty) empty.remove();
}

function currentTurnDescriptor() {
  const step = Math.max(1, Number(state.stepInTurn) || 1);
  if (state.userTurn <= 0) {
    return { key: `earlier:${step}`, label: `Earlier · Turn ${step}` };
  }
  if (state.userTurn === 1) {
    return { key: `1:${step}`, label: `Turn ${step}` };
  }
  return { key: `${state.userTurn}:${step}`, label: `Follow-up ${state.userTurn - 1} · Turn ${step}` };
}

function setGroupCollapsed(group, collapsed) {
  if (!group) return;
  group.collapsed = Boolean(collapsed);
  group.groupEl.classList.toggle('collapsed', group.collapsed);
  group.headerBtn.setAttribute('aria-expanded', String(!group.collapsed));
}

function updateTurnGroupMeta(group) {
  if (!group) return;
  const parts = [`${group.count} event${group.count === 1 ? '' : 's'}`];
  if (group.tools > 0) {
    parts.push(`${group.tools} tool${group.tools === 1 ? '' : 's'}`);
  }
  if (group.verifyLabel) {
    parts.push(group.verifyLabel);
  }
  group.metaEl.textContent = parts.join(' · ');
}

function syncTraceToggleAllButton() {
  const btn = $('traceToggleAllBtn');
  if (!btn) return;
  const groups = Array.from(state.turnGroups.values());
  const anyCollapsed = groups.some((g) => g.collapsed);
  btn.textContent = anyCollapsed ? 'Expand all' : 'Collapse all';
  btn.disabled = groups.length === 0;
}

function toggleAllTraceTurns() {
  const groups = Array.from(state.turnGroups.values());
  if (groups.length === 0) return;
  const anyCollapsed = groups.some((g) => g.collapsed);
  const nextCollapsed = !anyCollapsed;
  for (const group of groups) {
    group.manualToggle = true;
    setGroupCollapsed(group, nextCollapsed);
  }
  syncTraceToggleAllButton();
}

function autoCollapseOlderTurns() {
  if (state.turnOrder.length < 2) return;
  for (let i = 0; i < state.turnOrder.length; i++) {
    const group = state.turnGroups.get(state.turnOrder[i]);
    if (!group || group.manualToggle) continue;
    setGroupCollapsed(group, true);
  }
  syncTraceToggleAllButton();
}

function ensureTurnGroup() {
  const timeline = $('timeline');
  const { key, label } = currentTurnDescriptor();
  let group = state.turnGroups.get(key);
  if (group) return group;

  const groupEl = el('div', 'trace-turn-group');
  groupEl.dataset.turnKey = key;
  const headerBtn = el('button', 'trace-turn-header');
  headerBtn.type = 'button';
  headerBtn.setAttribute('aria-expanded', 'true');
  const chevron = el('span', 'trace-turn-chevron', '›');
  chevron.setAttribute('aria-hidden', 'true');
  const titleEl = el('span', 'trace-turn-title', label);
  const metaEl = el('span', 'trace-turn-meta', '0 events');
  headerBtn.append(chevron, titleEl, metaEl);
  const bodyEl = el('div', 'trace-turn-body');
  groupEl.append(headerBtn, bodyEl);

  group = {
    key,
    label,
    groupEl,
    headerBtn,
    metaEl,
    bodyEl,
    count: 0,
    tools: 0,
    verifyLabel: '',
    collapsed: false,
    manualToggle: false
  };
  headerBtn.addEventListener('click', () => {
    group.manualToggle = true;
    setGroupCollapsed(group, !group.collapsed);
    syncTraceToggleAllButton();
  });

  state.turnGroups.set(key, group);
  if (state.prependingHistory && state.historyAnchorGroup && state.historyAnchorGroup.parentNode === timeline) {
    timeline.insertBefore(groupEl, state.historyAnchorGroup);
    state.turnOrder.unshift(key);
  } else if (state.appendingHistory) {
    timeline.appendChild(groupEl);
    state.turnOrder.unshift(key);
  } else if (state.traceOrder === 'desc') {
    timeline.insertBefore(groupEl, timeline.firstChild);
    state.turnOrder.push(key);
  } else {
    timeline.appendChild(groupEl);
    state.turnOrder.push(key);
  }
  syncTraceToggleAllButton();
  return group;
}

function traceEntry(kind, timestamp) {
  ensureTimelineReady();
  const timeline = $('timeline');
  const stick = state.traceOrder === 'desc'
    ? timeline.scrollTop <= 80
    : timeline.scrollTop + timeline.clientHeight >= timeline.scrollHeight - 80;
  const group = ensureTurnGroup();
  const entry = el('div', `trace-entry ${kind}`);
  const dot = el('div', 'trace-dot');
  const top = el('div', 'trace-top');
  const kindLabel = kind === 'verify' ? 'verification' : kind === 'tool' ? 'tool call' : kind === 'llm' ? 'llm request' : kind === 'user' ? 'you' : kind;
  const label = el('span', 'trace-kind', kindLabel);
  const time = el('span', 'trace-time', timeLabel(timestamp));
  top.append(label, time);
  entry.append(dot, top);
  if (state.traceOrder === 'desc' && !state.prependingHistory) {
    group.bodyEl.insertBefore(entry, group.bodyEl.firstChild);
  } else {
    group.bodyEl.appendChild(entry);
  }
  group.count += 1;
  if (kind === 'tool') group.tools += 1;
  updateTurnGroupMeta(group);
  state.timelineCount += 1;
  $('traceCount').textContent = String(state.timelineCount);
  if (stick) timeline.scrollTop = state.traceOrder === 'desc' ? 0 : timeline.scrollHeight;
  return { entry, top, group };
}

function setView(view = 'session') {
  const next = view === 'trace' ? 'trace' : 'session';
  state.view = next;
  document.body.classList.toggle('trace-mode', next === 'trace');
  const sessionTab = $('sessionTab');
  const traceTab = $('traceTab');
  if (sessionTab && traceTab) {
    sessionTab.classList.toggle('active', next === 'session');
    traceTab.classList.toggle('active', next === 'trace');
    sessionTab.setAttribute('aria-selected', String(next === 'session'));
    traceTab.setAttribute('aria-selected', String(next === 'trace'));
  }
  if (next === 'trace') scrollTimeline(true);
}

function setContextOpen(open) {
  const isOpen = Boolean(open);
  document.body.classList.toggle('context-open', isOpen);
  const backdrop = $('contextBackdrop');
  if (backdrop) backdrop.classList.toggle('hidden', !isOpen);
  const button = $('contextBtn');
  if (button) button.setAttribute('aria-expanded', String(isOpen));
}

function setTraceOrder(order) {
  const next = order === 'desc' ? 'desc' : 'asc';
  if (state.traceOrder === next) return;
  state.traceOrder = next;
  const timeline = $('timeline');
  const groups = Array.from(timeline.children).filter((node) => node.classList.contains('trace-turn-group'));
  groups.reverse().forEach((groupNode) => {
    const body = groupNode.querySelector('.trace-turn-body');
    if (body) {
      Array.from(body.children).reverse().forEach((entry) => body.appendChild(entry));
    }
    timeline.appendChild(groupNode);
  });
  $('traceOrderAsc').classList.toggle('active', next === 'asc');
  $('traceOrderDesc').classList.toggle('active', next === 'desc');
  $('traceOrderAsc').setAttribute('aria-pressed', String(next === 'asc'));
  $('traceOrderDesc').setAttribute('aria-pressed', String(next === 'desc'));
  timeline.scrollTop = next === 'desc' ? 0 : timeline.scrollHeight;
  updateHistoryBar();
}

function scrollTimeline(force = false) {
  const timeline = $('timeline');
  const stick = state.traceOrder === 'desc'
    ? timeline.scrollTop <= 140
    : timeline.scrollTop + timeline.clientHeight >= timeline.scrollHeight - 140;
  if (force || stick) {
    requestAnimationFrame(() => {
      timeline.scrollTop = state.traceOrder === 'desc' ? 0 : timeline.scrollHeight;
    });
  }
}

function appendInline(parent, text) {
  const parts = String(text ?? '').split(/(`[^`]+`|\*\*[^*]+\*\*)/g);
  for (const part of parts) {
    if (!part) continue;
    if (part.startsWith('`') && part.endsWith('`') && part.length > 2) {
      parent.appendChild(el('code', null, part.slice(1, -1)));
    } else if (part.startsWith('**') && part.endsWith('**') && part.length > 4) {
      parent.appendChild(el('strong', null, part.slice(2, -2)));
    } else {
      parent.appendChild(document.createTextNode(part));
    }
  }
}

function appendTextBlock(parent, block) {
  const lines = block.split('\n');
  const meaningful = lines.filter((line) => line.trim().length > 0);
  if (meaningful.length === 0) return;

  if (meaningful.every((line) => /^[-*]\s+/.test(line.trim()))) {
    for (const line of meaningful) {
      const item = el('span', 'md-li');
      appendInline(item, line.trim().replace(/^[-*]\s+/, ''));
      parent.appendChild(item);
    }
    return;
  }

  if (meaningful.length === 1 && /^#{1,4}\s+/.test(meaningful[0].trim())) {
    const heading = el('span', 'md-h');
    appendInline(heading, meaningful[0].trim().replace(/^#{1,4}\s+/, ''));
    parent.appendChild(heading);
    return;
  }

  const paragraph = el('span');
  appendInline(paragraph, block.trim());
  parent.appendChild(paragraph);
  parent.appendChild(document.createTextNode('\n'));
}

function renderMarkdown(parent, text) {
  const source = String(text ?? '');
  if (!source.trim()) return;
  const fence = /```([^\n`]*)\n([\s\S]*?)```/g;
  let cursor = 0;
  let match;
  while ((match = fence.exec(source)) !== null) {
    const before = source.slice(cursor, match.index).trim();
    if (before) appendTextBlock(parent, before);
    const code = el('code', null, match[2].replace(/\s+$/, ''));
    const pre = el('pre', 'md-code');
    pre.appendChild(code);
    parent.appendChild(pre);
    cursor = fence.lastIndex;
  }
  const tail = source.slice(cursor).trim();
  if (tail) appendTextBlock(parent, tail);
}

function addLlmRequest(data, timestamp, seq = 0) {
  const raw = typeof data.body === 'string' ? data.body
    : typeof data.bodyPreview === 'string' ? data.bodyPreview : '';
  if (!raw.trim() && !data.bodyOmitted) return;
  const { entry, top } = traceEntry('llm', timestamp);
  const messages = Number(data.messages || 0);
  const tools = Number(data.tools || 0);
  const chars = Number(data.chars || raw.length);
  top.appendChild(el('span', 'trace-tag', `${messages} messages`));

  const details = el('details', 'llm-request');
  const summary = el('summary', 'llm-request-summary');
  summary.append(
    el('span', 'llm-request-title', 'request body'),
    el('span', 'llm-request-meta', `${tools} tools · ${chars.toLocaleString()} chars`)
  );
  const pre = el('pre', 'llm-request-body', prettyArguments(raw));
  details.append(summary, pre);
  if (data.bodyOmitted && seq > 0) {
    const load = el('button', 'ghost small llm-load-full', 'Load full request body');
    load.type = 'button';
    load.addEventListener('click', async () => {
      load.disabled = true;
      load.textContent = 'Loading…';
      try {
        const event = await api(`/api/runs/${encodeURIComponent(state.selectedId)}/history/${seq}`);
        const full = event?.data?.body;
        if (typeof full !== 'string') throw new Error('Full request body unavailable');
        pre.textContent = prettyArguments(full);
        load.remove();
      } catch (error) {
        load.disabled = false;
        load.textContent = 'Retry full body';
        toast(error.message, true);
      }
    });
    details.appendChild(load);
  }
  entry.appendChild(details);
  scrollTimeline();
}

function addAssistant(data, timestamp) {
  const content = data.content || '';
  const toolCalls = Array.isArray(data.toolCalls) ? data.toolCalls : [];
  if (!content.trim() && toolCalls.length === 0) return;
  const { entry, top } = traceEntry('assistant', timestamp);
  if (toolCalls.length > 0) {
    top.appendChild(el('span', 'trace-tag', `${toolCalls.length} call${toolCalls.length === 1 ? '' : 's'}`));
  }
  const text = el('div', 'assistant-text');
  if (content.trim()) {
    renderMarkdown(text, content);
  } else {
    text.textContent = `Requesting ${toolCalls.join(', ')}…`;
  }
  entry.appendChild(text);
  scrollTimeline();
}

function prettyArguments(raw) {
  if (typeof raw !== 'string') {
    try {
      return JSON.stringify(raw, null, 2);
    } catch (error) {
      return String(raw);
    }
  }
  try {
    return JSON.stringify(JSON.parse(raw), null, 2);
  } catch (error) {
    return raw;
  }
}

function compactArguments(raw) {
  if (typeof raw !== 'string') {
    try {
      return JSON.stringify(raw);
    } catch (error) {
      return String(raw);
    }
  }
  try {
    return JSON.stringify(JSON.parse(raw));
  } catch (error) {
    return raw;
  }
}

function addToolStart(data, timestamp) {
  const id = data.id || `tool-${state.timelineCount}`;
  const { entry } = traceEntry('tool', timestamp);
  const details = el('details', 'tool-call');
  details.open = true;
  const summary = el('summary');
  const name = el('span', 'tool-name', data.name || 'tool');
  const argsPreview = el('span', 'tool-args-preview', truncate(compactArguments(data.arguments || ''), 95));
  const status = el('span', 'tool-status running', 'running');
  const duration = el('span', 'tool-duration', '');
  summary.append(name, argsPreview, status, duration);

  const detail = el('div', 'tool-detail');
  const argsLabel = el('span', 'tool-label', 'arguments');
  const args = el('pre', 'tool-code', prettyArguments(data.arguments || '{}'));
  const outputLabel = el('span', 'tool-label', 'output');
  const output = el('pre', 'tool-output', 'Waiting for output…');
  detail.append(argsLabel, args, outputLabel, output);
  details.append(summary, detail);
  entry.appendChild(details);
  state.toolNodes.set(id, { entry, status, duration, output, name: data.name || 'tool' });
  scrollTimeline();
}

function addToolEnd(data, timestamp) {
  const id = data.id || '';
  let node = state.toolNodes.get(id);
  if (!node) {
    const { entry } = traceEntry('tool', timestamp);
    const details = el('details', 'tool-call');
    const summary = el('summary');
    const name = el('span', 'tool-name', data.name || 'tool');
    const argsPreview = el('span', 'tool-args-preview', '');
    const status = el('span', 'tool-status', '');
    const duration = el('span', 'tool-duration', '');
    summary.append(name, argsPreview, status, duration);
    const detail = el('div', 'tool-detail');
    const output = el('pre', 'tool-output', '');
    detail.append(output);
    details.append(summary, detail);
    entry.appendChild(details);
    node = { entry, status, duration, output, name: data.name || 'tool' };
    state.toolNodes.set(id, node);
  }
  const ok = Boolean(data.ok);
  node.status.className = `tool-status ${ok ? 'ok' : 'error'}`;
  node.status.textContent = ok ? 'ok' : 'error';
  node.duration.textContent = formatDuration(data.durationMs);
  node.output.textContent = data.output || '(no output)';
  node.output.classList.toggle('error', !ok);
  if (data.data && Object.keys(data.data).length > 0) {
    const metaLabel = el('span', 'tool-label', 'metadata');
    const meta = el('pre', 'tool-code', JSON.stringify(data.data, null, 2));
    node.output.parentElement.appendChild(metaLabel);
    node.output.parentElement.appendChild(meta);
  }
  scrollTimeline();
}

function addVerification(data, timestamp) {
  const { entry, group } = traceEntry('verify', timestamp);
  const ok = Boolean(data.ok);
  const skipped = Boolean(data.skipped);
  if (group) {
    group.verifyLabel = skipped ? 'verify skipped' : ok ? 'build passed' : 'build failed';
    updateTurnGroupMeta(group);
  }
  entry.classList.add(ok ? 'ok' : 'fail');
  const box = el('div', `verify-box ${ok ? '' : 'fail'}${skipped ? ' skip' : ''}`.trim());
  const title = el('div', 'verify-title');
  title.append(el('span', null, skipped ? '—' : ok ? '✓' : '×'), el('span', null,
    skipped ? 'verification skipped' : ok ? 'build passed' : 'build failed'));
  box.appendChild(title);
  box.appendChild(el('p', 'verify-summary', data.summary || 'No verification summary.'));
  if (data.command) box.appendChild(el('p', 'verify-command', data.command));
  if (data.output) box.appendChild(el('pre', 'verify-output', data.output));
  entry.appendChild(box);
  scrollTimeline();
}

function addCompaction(data, timestamp) {
  const { entry } = traceEntry('system', timestamp);
  const note = el('div', 'system-note');
  const parts = [`${data.removed ?? 0} messages removed`];
  if (data.microCompacted) parts.push(`${data.microCompacted} tool outputs micro-compacted`);
  if (data.truncated) parts.push(`${data.truncated} messages truncated`);
  if (data.summarized) parts.push('model summary added');
  const tokenPart = (data.beforeTokens || data.afterTokens)
    ? `, ${Number(data.beforeTokens || 0).toLocaleString()} → ${Number(data.afterTokens || 0).toLocaleString()} tokens`
    : '';
  note.append(
    el('span', 'system-key', 'context compacted · '),
    document.createTextNode(`${parts.join(' · ')}${tokenPart}`)
  );
  entry.appendChild(note);
  scrollTimeline();
}

function addReflection(data, timestamp, recorded) {
  const { entry } = traceEntry('system', timestamp);
  const note = el('div', 'system-note');
  note.append(
    el('span', 'system-key', recorded ? 'reflection recorded · ' : 'reflection requested · '),
    document.createTextNode(recorded
      ? 'the model recorded a diagnosis and next action'
      : `${data.noProgressTurns ?? 0} turns without workspace or verification progress`)
  );
  entry.appendChild(note);
  if (data.message || data.arguments) {
    entry.appendChild(el('pre', 'reflection-body', data.arguments || data.message));
  }
  scrollTimeline();
}

function addGoalReview(data, timestamp) {
  const { entry } = traceEntry('system', timestamp);
  const note = el('div', 'system-note goal-review');
  note.append(
    el('span', 'system-key', data.aligned ? 'goal review passed · ' : 'goal review rejected · '),
    document.createTextNode(data.aligned ? 'final answer matches the original task' : 'missing requirements were sent back to the model')
  );
  entry.appendChild(note);
  const details = [];
  if (Array.isArray(data.missing)) details.push(...data.missing);
  if (Array.isArray(data.issues)) details.push(...data.issues);
  if (!data.aligned && details.length) {
    entry.appendChild(el('pre', 'reflection-body', details.join('\n')));
  }
  scrollTimeline();
}

function addFinish(snapshot) {
  const status = normalizeStatus(snapshot.status);
  const { entry } = traceEntry('finish', snapshot.finishedAt || Date.now());
  entry.classList.toggle('fail', status === 'FAILED');
  const box = el('div', `finish-box${status === 'FAILED' ? ' fail' : ''}`);
  const head = el('div', 'finish-head');
  const title = status === 'SUCCEEDED' ? 'task complete · verified' : status === 'FAILED' ? 'run failed' : status === 'CANCELLED' ? 'run cancelled' : status === 'LOOP_DETECTED' ? 'loop guard stopped the run' : status === 'BUDGET_EXCEEDED' ? 'token budget reached' : 'turn limit reached';
  head.append(el('span', null, title), el('span', null, snapshot.id || ''));
  box.appendChild(head);

  const answer = snapshot.finalAnswer || snapshot.error || '';
  if (answer) {
    const body = el('div', 'finish-answer');
    renderMarkdown(body, answer);
    box.appendChild(body);
  }
  const meta = el('div', 'finish-meta');
  const tokens = snapshot.usage ? snapshot.usage.totalTokens || 0 : 0;
  meta.textContent = `${snapshot.step || 0} turns · ${tokens.toLocaleString()} tokens` + (snapshot.verification ? ` · ${snapshot.verification}` : '');
  box.appendChild(meta);
  entry.appendChild(box);
  scrollTimeline(true);
}

/* ------------------------------------------------------------------ timers */

function startTimer() {
  stopTimer();
  updateElapsed();
  state.elapsedTimer = setInterval(updateElapsed, 1000);
}

function stopTimer() {
  if (state.elapsedTimer) {
    clearInterval(state.elapsedTimer);
    state.elapsedTimer = null;
  }
}

function updateElapsed() {
  if (!state.startedAt) {
    $('runElapsed').textContent = '00:00';
    return;
  }
  const end = state.terminal && state.finishedAt ? state.finishedAt : Date.now();
  $('runElapsed').textContent = formatElapsed(end - state.startedAt);
}

/* ------------------------------------------------------------------ composer */

async function startRun() {
  const task = $('taskInput').value.trim();
  if (!task) {
    toast('Write a task first.', true);
    $('taskInput').focus();
    return;
  }
  if (!state.config || !state.config.apiKeyConfigured) {
    toast('DEEPSEEK_API_KEY is missing. Set it in .env and restart the server.', true);
    return;
  }
  if (state.starting) return;
  state.starting = true;
  syncStartButton();
  const label = $('startBtn').querySelector('span');
  label.textContent = 'Starting…';
  const continuing = Boolean(state.selectedId && state.terminal);
  try {
    const result = continuing
      ? await api(`/api/runs/${encodeURIComponent(state.selectedId)}/messages`, {
          method: 'POST',
          body: JSON.stringify({ message: task })
        })
      : await api('/api/runs', {
          method: 'POST',
          body: JSON.stringify({ task, team: state.newTeamEnabled })
        });
    const snapshot = result.run;
    state.runs = [snapshot, ...state.runs.filter((run) => run.id !== snapshot.id)];
    renderRunList();
    $('taskInput').value = '';
    updateCharCount();
    if (continuing) {
      state.terminal = false;
      state.finishRendered = false;
      state.visited.clear();
      state.currentStep = 0;
      state.verification = null;
      applySnapshot(snapshot, false);
      renderVerificationPending();
      if (!state.es) connect(snapshot.id, state.lastSeq);
      toast('Follow-up sent. The session keeps its workspace and transcript.');
    } else {
      await selectRun(snapshot.id);
      toast('Run started. The agent is working in an isolated workspace.');
    }
  } catch (error) {
    toast(error.message, true);
  } finally {
    state.starting = false;
    syncStartButton();
    syncTeamStartToggle();
  }
}

function newRun() {
  stopStream();
  stopTimer();
  state.selectedId = null;
  state.selectionToken += 1;
  state.newTeamEnabled = false;
  showEmpty();
  renderRunList();
  $('taskInput').focus();
}

async function forkRun() {
  const id = state.selectedId;
  if (!id) return;
  const button = $('forkBtn');
  button.disabled = true;
  try {
    const data = await api(`/api/runs/${encodeURIComponent(id)}/fork`, { method: 'POST', body: '{}' });
    state.runs = [data.run, ...state.runs.filter((run) => run.id !== data.run.id)];
    renderRunList();
    await selectRun(data.run.id);
    toast('Forked into a new session. Send a message to continue from here.');
  } catch (error) {
    toast(error.message, true);
  } finally {
    button.disabled = false;
  }
}

async function cancelRun() {
  const id = state.selectedId;
  if (!id) return;
  $('cancelBtn').disabled = true;
  try {
    const snapshot = await api(`/api/runs/${encodeURIComponent(id)}/cancel`, { method: 'POST' });
    applySnapshot(snapshot, false);
    toast('Cancellation requested.');
  } catch (error) {
    toast(error.message, true);
  } finally {
    $('cancelBtn').disabled = false;
  }
}

/* ------------------------------------------------------------------ modals */

function openModal(title) {
  state.lastFocused = document.activeElement;
  $('modalTitle').textContent = title;
  $('modalBody').replaceChildren();
  $('modalBackdrop').classList.remove('hidden');
  document.body.classList.add('modal-open');
  $('modalClose').focus();
}

function closeModal() {
  $('modalBackdrop').classList.add('hidden');
  document.body.classList.remove('modal-open');
  if (state.lastFocused && state.lastFocused.focus) {
    state.lastFocused.focus();
  }
}

function modalLoading(message) {
  $('modalBody').appendChild(el('p', 'modal-lede', message));
}




async function showTeam() {
  const id = state.selectedId;
  if (!id) {
    toast('Select a session first.', true);
    return;
  }
  openModal('Team');
  modalLoading('Reading team board...');
  try {
    const data = await api(`/api/runs/${encodeURIComponent(id)}/team`);
    const body = $('modalBody');
    body.replaceChildren();

    const enabled = Boolean(data.enabled);
    const head = el('div', 'team-head');
    const copy = el('div', '');
    copy.appendChild(el('p', 'modal-lede',
      enabled
        ? `${data.members.length} member${data.members.length === 1 ? '' : 's'} · ${data.tasks.filter(t => t.status !== 'deleted').length} task${data.tasks.filter(t => t.status !== 'deleted').length === 1 ? '' : 's'} · Lead approval on.`
        : 'Team mode is off for this session. The toggle is session-scoped; the global default is off.'));
    copy.appendChild(el('p', 'team-hint', 'Teammates share this workspace and run in the background. Task changes do not wake them; messages do.'));
    head.appendChild(copy);
    const toggleLabel = el('label', 'team-toggle');
    const toggle = el('input');
    toggle.type = 'checkbox';
    toggle.checked = enabled;
    toggle.addEventListener('change', async () => {
      toggle.disabled = true;
      try {
        await api(`/api/runs/${encodeURIComponent(id)}/team`, {
          method: 'POST',
          body: JSON.stringify({ enabled: toggle.checked })
        });
        toast(toggle.checked ? 'Team mode enabled for this session.' : 'Team mode disabled for this session.');
        await showTeam();
      } catch (error) {
        toggle.checked = enabled;
        toast(error.message, true);
      } finally {
        toggle.disabled = false;
      }
    });
    toggleLabel.appendChild(toggle);
    toggleLabel.appendChild(document.createTextNode(enabled ? 'Enabled' : 'Enable team'));
    head.appendChild(toggleLabel);
    body.appendChild(head);

    if (enabled) {
      const memberSection = el('section', 'team-section');
      const memberHead = el('div', 'team-section-head');
      memberHead.appendChild(el('h3', '', `Members · ${data.members.length}`));
      const refresh = el('button', 'ghost', 'Refresh');
      refresh.type = 'button';
      refresh.addEventListener('click', showTeam);
      memberHead.appendChild(refresh);
      memberSection.appendChild(memberHead);
      if (!data.members.length) {
        memberSection.appendChild(el('p', 'team-empty', 'No teammates yet. The Lead can call team_spawn.'));
      } else {
        const list = el('div', 'team-member-list');
        for (const member of data.members) {
          const row = el('div', 'team-member');
          const name = el('div', 'team-member-name');
          name.appendChild(el('strong', '', member.name || member.id));
          name.appendChild(el('span', `team-dot ${member.running ? 'running' : 'idle'}`, member.running ? 'running' : 'idle'));
          row.appendChild(name);
          row.appendChild(el('code', 'team-member-id', member.id));
          if (member.currentTask) row.appendChild(el('p', 'team-task-current', member.currentTask));
          if (member.lastError) row.appendChild(el('p', 'team-error', member.lastError));
          else if (member.lastResult) row.appendChild(el('p', 'team-result', String(member.lastResult).slice(0, 500)));
          list.appendChild(row);
        }
        memberSection.appendChild(list);
      }
      body.appendChild(memberSection);

      const taskSection = el('section', 'team-section');
      taskSection.appendChild(el('h3', '', `Tasks · ${data.tasks.filter(t => t.status !== 'deleted').length}`));
      const tasks = data.tasks.filter(t => t.status !== 'deleted');
      if (!tasks.length) {
        taskSection.appendChild(el('p', 'team-empty', 'No tasks yet. The Lead can call team_task_create.'));
      } else {
        for (const task of tasks) {
          const card = el('div', 'team-task');
          const top = el('div', 'team-task-top');
          top.appendChild(el('span', 'team-task-id', task.id));
          top.appendChild(el('span', `team-status ${task.status}`, task.status.replace('_', ' ')));
          top.appendChild(el('span', 'team-task-rev', `rev ${task.revision}`));
          card.appendChild(top);
          card.appendChild(el('strong', '', task.subject));
          if (task.ownerName) card.appendChild(el('span', 'team-task-owner', `@${task.ownerName}`));
          if (task.blockedBy?.length) card.appendChild(el('span', 'team-task-blocked', `blocked by ${task.blockedBy.join(', ')}`));
          if (task.writeScopes?.length) card.appendChild(el('span', 'team-task-scopes', task.writeScopes.join(' · ')));
          if (task.description) card.appendChild(el('p', 'team-task-desc', task.description));
          taskSection.appendChild(card);
        }
      }
      body.appendChild(taskSection);

      const permissions = data.pendingPermissions || [];
      if (permissions.length) {
        const permissionSection = el('section', 'team-section team-permissions');
        permissionSection.appendChild(el('h3', '', `Pending approvals · ${permissions.length}`));
        for (const permission of permissions) {
          const card = el('div', 'team-permission');
          card.appendChild(el('strong', '', permission.summary || permission.tool));
          card.appendChild(el('p', 'team-task-desc', `${permission.memberName || permission.memberId} · ${permission.kind} · ${permission.detail || ''}`));
          const actions = el('div', 'modal-actions');
          for (const [label, decision] of [['Deny', 'deny'], ['Allow once', 'allow'], ['Allow for session', 'allow']]) {
            const button = el('button', decision === 'allow' ? 'primary' : 'ghost', label);
            button.type = 'button';
            button.addEventListener('click', async () => {
              button.disabled = true;
              try {
                await api(`/api/runs/${encodeURIComponent(id)}/team/permissions/${encodeURIComponent(permission.id)}`, {
                  method: 'POST',
                  body: JSON.stringify({ decision, scope: label === 'Allow for session' ? 'session' : 'once' })
                });
                toast(decision === 'allow' ? 'Approved.' : 'Denied.');
                await showTeam();
              } catch (error) {
                toast(error.message, true);
              } finally {
                button.disabled = false;
              }
            });
            actions.appendChild(button);
          }
          card.appendChild(actions);
          permissionSection.appendChild(card);
        }
        body.appendChild(permissionSection);
      }
    }
  } catch (error) {
    $('modalBody').replaceChildren(el('div', 'modal-error', error.message));
  }
}


async function showMemory(activeTab = 'active') {
  const tab = activeTab === 'pending' ? 'pending' : 'active';
  openModal('Memory');
  modalLoading('Reading Mem0 memory...');
  try {
    const [health, items, pending] = await Promise.all([
      api('/api/memory/health'),
      api('/api/memory').catch(() => []),
      api('/api/memory/pending').catch(() => [])
    ]);
    const body = $('modalBody');
    body.replaceChildren();
    const status = el('p', 'modal-lede',
      health.available
        ? `Connected to ${health.endpoint || 'Mem0'} · ${items.length} active · ${pending.length} pending review.`
        : `Memory is ${health.mode || 'off'} · ${health.message || 'not connected'} (${pending.length} pending locally).`);
    body.appendChild(status);

    const tabs = el('div', 'memory-tabs');
    const activeBtn = el('button', `ghost small${tab === 'active' ? ' active-tab' : ''}`, `Active (${items.length})`);
    activeBtn.type = 'button';
    activeBtn.addEventListener('click', () => showMemory('active'));
    const pendingBtn = el('button', `ghost small${tab === 'pending' ? ' active-tab' : ''}`, `Pending (${pending.length})`);
    pendingBtn.type = 'button';
    pendingBtn.addEventListener('click', () => showMemory('pending'));
    tabs.append(activeBtn, pendingBtn);
    body.appendChild(tabs);

    const actions = el('div', 'modal-actions');
    const refresh = el('button', 'ghost', 'Refresh');
    refresh.type = 'button';
    refresh.addEventListener('click', () => showMemory(tab));
    const exportButton = el('button', 'ghost', 'Export JSON');
    exportButton.type = 'button';
    exportButton.addEventListener('click', async () => {
      try {
        const data = await api('/api/memory/export');
        const blob = new Blob([typeof data === 'string' ? data : JSON.stringify(data, null, 2)], { type: 'application/json' });
        const link = document.createElement('a');
        link.href = URL.createObjectURL(blob);
        link.download = 'jade-memories.json';
        link.click();
        URL.revokeObjectURL(link.href);
      } catch (error) {
        toast(error.message, true);
      }
    });
    actions.append(refresh, exportButton);
    body.appendChild(actions);

    if (tab === 'pending') {
      if (!pending.length) {
        body.appendChild(el('p', 'modal-lede', 'No candidate memories waiting for review.'));
        return;
      }
      const pendingList = el('div', 'memory-list');
      pending.forEach((item) => {
        const row = el('div', 'memory-item pending-memory-item');
        const copy = el('div', 'memory-copy');
        const pct = `${Math.round(Number(item.confidence || 0) * 100)}%`;
        copy.append(
          el('div', 'memory-text', item.statement || ''),
          el('div', 'memory-meta', [item.kind, item.scope, `confidence ${pct}`, item.sourceRunId].filter(Boolean).join(' · '))
        );
        if (item.evidenceQuote) {
          copy.appendChild(el('div', 'memory-quote', `"${item.evidenceQuote}" (${item.evidenceSource || 'user'})`));
        }
        if (item.reason) {
          copy.appendChild(el('div', 'memory-meta', item.reason));
        }
        const btnWrap = el('div', 'memory-item-actions');
        const approve = el('button', 'ghost accent-ghost', 'Approve');
        approve.type = 'button';
        approve.addEventListener('click', async () => {
          approve.disabled = true;
          try {
            await api(`/api/memory/pending/${encodeURIComponent(item.id)}/approve`, { method: 'POST', body: '{}' });
            toast('Memory approved and promoted to active.');
            showMemory('pending');
          } catch (error) {
            approve.disabled = false;
            toast(error.message, true);
          }
        });
        const reject = el('button', 'ghost danger', 'Reject');
        reject.type = 'button';
        reject.addEventListener('click', async () => {
          reject.disabled = true;
          try {
            await api(`/api/memory/pending/${encodeURIComponent(item.id)}/reject`, { method: 'POST', body: '{}' });
            toast('Pending memory rejected.');
            showMemory('pending');
          } catch (error) {
            reject.disabled = false;
            toast(error.message, true);
          }
        });
        btnWrap.append(approve, reject);
        row.append(copy, btnWrap);
        pendingList.appendChild(row);
      });
      body.appendChild(pendingList);
      return;
    }

    if (!items.length) {
      body.appendChild(el('p', 'modal-lede', 'No stored active memories for this project yet.'));
      return;
    }
    const list = el('div', 'memory-list');
    items.forEach((item) => {
      const row = el('div', 'memory-item');
      const copy = el('div', 'memory-copy');
      copy.append(
        el('div', 'memory-text', item.text || ''),
        el('div', 'memory-meta', [item.kind, item.scope, item.projectId && item.projectId !== item.scope ? item.projectId : null].filter(Boolean).join(' · '))
      );
      const forget = el('button', 'ghost danger', 'Delete');
      forget.type = 'button';
      forget.addEventListener('click', async () => {
        if (!confirm('Delete this memory?')) return;
        try {
          await api(`/api/memory/${encodeURIComponent(item.id)}`, { method: 'DELETE' });
          showMemory('active');
        } catch (error) {
          toast(error.message, true);
        }
      });
      row.append(copy, forget);
      list.appendChild(row);
    });
    body.appendChild(list);
  } catch (error) {
    $('modalBody').replaceChildren(el('div', 'modal-error', error.message));
  }
}

function formatEvalPct(value) {
  const n = Number(value || 0);
  return `${(n * 100).toFixed(1)}%`;
}

function formatEvalSignedPct(value) {
  const n = Number(value || 0) * 100;
  return `${n >= 0 ? '+' : ''}${n.toFixed(1)}%`;
}

async function showEvals(selectedEvalId = null, baselineEvalId = '') {
  openModal('Evals');
  modalLoading('Loading Jade Eval benchmark runs…');
  try {
    const runs = await api('/api/evals?limit=50');
    const body = $('modalBody');
    body.replaceChildren();

    if (!Array.isArray(runs) || runs.length === 0) {
      body.appendChild(el('p', 'modal-lede',
        'No evaluation runs recorded yet. Execute the deterministic T0 replay suite or a live DeepSeek benchmark from the CLI:'));
      body.appendChild(el('pre', 'preview-code',
        './run.sh --eval --suite t0 --eval-mode replay --label ci-smoke\n'
        + './run.sh --eval --suite t1 --trials 3 --eval-mode live --label v1.4-baseline'));
      return;
    }

    const activeId = selectedEvalId && runs.some((r) => r.evalId === selectedEvalId)
      ? selectedEvalId
      : runs[0].evalId;
    const baseQuery = baselineEvalId ? `?baseline=${encodeURIComponent(baselineEvalId)}` : '';
    const detail = await api(`/api/evals/${encodeURIComponent(activeId)}${baseQuery}`);
    const summary = detail.summary || runs[0];
    const breakdown = detail.breakdown || {};
    const trials = Array.isArray(detail.trials) ? detail.trials : [];
    const comparison = detail.comparison || null;

    const toolbar = el('div', 'eval-toolbar');
    const runGroup = el('label', 'eval-select-group');
    runGroup.appendChild(el('span', 'eval-select-label', 'Eval run'));
    const runSelect = el('select', 'eval-select');
    runSelect.id = 'evalRunSelect';
    runs.forEach((r) => {
      const opt = document.createElement('option');
      opt.value = r.evalId;
      const tag = r.label ? `[${r.label}] ` : '';
      opt.textContent = `${tag}${r.suiteName} · ${r.evalMode} · pass@1 ${formatEvalPct(r.passAt1)} (${r.evalId})`;
      opt.selected = r.evalId === activeId;
      runSelect.appendChild(opt);
    });
    runSelect.addEventListener('change', () => showEvals(runSelect.value, baselineSelect.value));
    runGroup.appendChild(runSelect);

    const baseGroup = el('label', 'eval-select-group');
    baseGroup.appendChild(el('span', 'eval-select-label', 'Compare baseline'));
    const baselineSelect = el('select', 'eval-select');
    baselineSelect.id = 'evalBaselineSelect';
    const noneOpt = document.createElement('option');
    noneOpt.value = '';
    noneOpt.textContent = 'None';
    baselineSelect.appendChild(noneOpt);
    runs.filter((r) => r.evalId !== activeId).forEach((r) => {
      const opt = document.createElement('option');
      opt.value = r.evalId;
      const tag = r.label ? `[${r.label}] ` : '';
      opt.textContent = `${tag}${r.suiteName} · ${r.evalId}`;
      opt.selected = r.evalId === baselineEvalId;
      baselineSelect.appendChild(opt);
    });
    baselineSelect.addEventListener('change', () => showEvals(runSelect.value, baselineSelect.value));
    baseGroup.appendChild(baselineSelect);

    const refreshBtn = el('button', 'ghost small', 'Refresh');
    refreshBtn.type = 'button';
    refreshBtn.addEventListener('click', () => showEvals(runSelect.value, baselineSelect.value));
    toolbar.append(runGroup, baseGroup, refreshBtn);
    body.appendChild(toolbar);

    const metaLine = [
      `suite ${summary.suiteName}`,
      `mode ${summary.evalMode}`,
      `sandbox ${summary.sandboxBackend || 'local'}`,
      `model ${summary.model || 'unknown'}`,
      `sha ${summary.gitSha || 'unknown'}`,
      `k=${summary.trialsPerCase || 1}`
    ];
    if (summary.label) metaLine.unshift(`label ${summary.label}`);
    body.appendChild(el('p', 'eval-meta-strip', metaLine.join(' · ')));

    const kpis = el('div', 'eval-kpi-grid');
    const kpiItems = [
      ['pass@1', formatEvalPct(summary.passAt1), `${summary.resolvedCases}/${summary.totalCases} cases`],
      [`pass@${summary.trialsPerCase || 1}`, formatEvalPct(summary.passAtK), `${summary.passedTrials}/${summary.totalTrials} trials`],
      [`pass^${summary.trialsPerCase || 1}`, formatEvalPct(summary.passHatK), 'all-k reliability'],
      ['False Success', formatEvalPct(summary.falseSuccessRate), 'claimed ok vs hidden fail'],
      ['P50 Turns', String(summary.p50Steps ?? 0), `P50 ${summary.p50DurationMs ?? 0} ms`],
      ['Tokens / Resolved', Number(summary.tokensPerResolvedTask || 0).toLocaleString(), `${Number(summary.totalTokens || 0).toLocaleString()} total`]
    ];
    kpiItems.forEach(([label, val, sub]) => {
      const card = el('div', 'eval-kpi-card');
      card.append(
        el('div', 'eval-kpi-label', label),
        el('div', 'eval-kpi-value', val),
        el('div', 'eval-kpi-sub', sub)
      );
      kpis.appendChild(card);
    });
    body.appendChild(kpis);

    if (comparison) {
      const gateFail = Boolean(comparison.regressionGateFailed);
      const cmpBox = el('div', `eval-compare-banner ${gateFail ? 'fail' : 'pass'}`);
      cmpBox.append(
        el('strong', 'eval-gate-pill', gateFail ? 'GATE FAIL' : 'GATE PASS'),
        el('span', null,
          `vs ${comparison.baselineEvalId} · Δpass@1 ${formatEvalSignedPct(comparison.passAt1Delta)}`
          + ` · Δpass^k ${formatEvalSignedPct(comparison.passHatKDelta)}`
          + ` · ΔFalseSuccess ${formatEvalSignedPct(comparison.falseSuccessRateDelta)}`
          + ` (${comparison.gateReason || 'PASS'})`)
      );
      body.appendChild(cmpBox);
    }

    const splitGrid = el('div', 'eval-split-grid');
    const langPanel = el('div', 'eval-subpanel');
    langPanel.appendChild(el('h4', 'eval-subhead', 'Language pass@1'));
    const byLang = breakdown.passAt1ByLanguage || {};
    const langEntries = Object.entries(byLang);
    if (!langEntries.length) {
      langPanel.appendChild(el('p', 'empty-note', 'No language breakdown.'));
    } else {
      langEntries.forEach(([lang, score]) => {
        const row = el('div', 'eval-bar-row');
        const track = el('div', 'eval-bar-track');
        const fill = el('div', 'eval-bar-fill');
        fill.style.width = `${Math.max(2, Math.round(Number(score || 0) * 100))}%`;
        track.appendChild(fill);
        row.append(
          el('span', 'eval-bar-name', lang),
          track,
          el('span', 'eval-bar-pct', formatEvalPct(score))
        );
        langPanel.appendChild(row);
      });
    }

    const failPanel = el('div', 'eval-subpanel');
    failPanel.appendChild(el('h4', 'eval-subhead', 'Failure taxonomy (8 buckets)'));
    const failCounts = Object.entries(breakdown.failureCounts || {});
    if (!failCounts.length) {
      failPanel.appendChild(el('div', 'eval-chip ok', 'NONE · 0 failed trials'));
    } else {
      const chipWrap = el('div', 'eval-chip-wrap');
      failCounts.forEach(([bucket, cnt]) => {
        chipWrap.appendChild(el('span', 'eval-chip bad', `${bucket} · ${cnt}`));
      });
      failPanel.appendChild(chipWrap);
    }
    splitGrid.append(langPanel, failPanel);
    body.appendChild(splitGrid);

    const tableWrap = el('div', 'eval-table-wrap');
    const table = el('table', 'eval-trial-table');
    const thead = el('thead');
    const htr = el('tr');
    ['Case', 'Category', 'Lang', '#', 'Result', 'Agent', 'Failure Bucket', 'Turns', 'Tokens', 'Time'].forEach((h) => {
      htr.appendChild(el('th', null, h));
    });
    thead.appendChild(htr);
    table.appendChild(thead);

    const tbody = el('tbody');
    trials.forEach((t) => {
      const tr = el('tr', t.passed ? 'trial-pass' : 'trial-fail');
      const resTd = el('td');
      resTd.appendChild(el('span', `eval-badge ${t.passed ? 'ok' : 'bad'}`, t.passed ? 'PASS' : 'FAIL'));
      tr.append(
        el('td', 'eval-case-cell', t.caseId || ''),
        el('td', null, t.category || ''),
        el('td', null, t.language || ''),
        el('td', null, String(t.trialNo ?? 1)),
        resTd,
        el('td', null, t.agentStatus || ''),
        el('td', null, t.failureCategory || 'NONE'),
        el('td', null, String(t.steps ?? 0)),
        el('td', null, Number(t.totalTokens || 0).toLocaleString()),
        el('td', null, `${t.durationMs ?? 0}ms`)
      );
      if (t.graderNotes) {
        tr.title = t.graderNotes;
      }
      tbody.appendChild(tr);
    });
    table.appendChild(tbody);
    tableWrap.appendChild(table);
    body.appendChild(tableWrap);
  } catch (error) {
    $('modalBody').replaceChildren(el('div', 'modal-error', error.message));
  }
}

function showHowItWorks() {
  openModal('How the agent works');
  const body = $('modalBody');
  body.appendChild(el('p', 'modal-lede',
    'Jade runs a full ten-phase pipeline on every model turn. A session keeps its workspace and transcript across follow-ups; each turn is capped by the configured limit so the agent can inspect, edit, compile, fix, and rerun without looping forever.'));

  const loop = el('div', 'how-grid');
  PHASES.forEach((phase, index) => {
    const step = el('div', 'how-step');
    step.append(
      el('div', 'how-num', String(index + 1).padStart(2, '0')),
      (() => {
        const copy = el('div');
        copy.append(el('strong', null, phase.label), el('p', null, phase.detail));
        return copy;
      })()
    );
    loop.appendChild(step);
  });
  const loopSection = el('section', 'modal-section');
  loopSection.append(el('h4', null, 'The ten-phase loop'), loop);
  body.appendChild(loopSection);

  const runtime = el('div', 'how-grid');
  const facts = [
    ['Languages', 'The workspace is detected as Java, Python, JavaScript, or Go from its source files. One run has one primary language; compile_code and run_code adapt to it.'],
    ['Tool registration', 'Twelve built-ins are registered in a ToolRegistry. Additional ToolProvider implementations are discovered at startup with Java ServiceLoader from META-INF/services.'],
    ['Skill discovery', 'At startup Jade walks skills/**/SKILL.md, parses simple frontmatter, scores the catalog against the task, injects the top two playbooks, and exposes load_skill for on-demand reads.'],
    ['Verification gate', 'After source edits, automatic verification runs Maven/javac, python3 -m py_compile, node --check, or go build through the real workspace. A failure is fed back to DeepSeek; success is the only path to a completed run.'],
    ['Sessions', 'A session owns one run id, one workspace, and one transcript. Sending a follow-up appends a user turn to the same transcript and reuses the open SSE stream; New run creates a fresh isolated workspace.'],
    ['Isolation limits', 'Each session gets its own agent-workspaces/run-* directory and all paths go through a workspace jail. Shell commands run with a sanitized environment and, on macOS, a sandbox-exec write jail with network denied by default. Reads and kernel isolation are still shared with the host; this is not a VM.'],
    ['Transport', 'The local HTTP server exposes a JSON API and an SSE event stream. The browser never receives the API key.']
  ];
  facts.forEach(([title, text]) => {
    const step = el('div', 'how-step');
    step.append(el('div', 'how-num', '·'), (() => {
      const copy = el('div');
      copy.append(el('strong', null, title), el('p', null, text));
      return copy;
    })());
    runtime.appendChild(step);
  });
  const runtimeSection = el('section', 'modal-section');
  runtimeSection.append(el('h4', null, 'Mechanisms'), runtime);
  body.appendChild(runtimeSection);
}

async function showSkills() {
  openModal('Skills');
  modalLoading('Discovering SKILL.md files…');
  try {
    state.skills = await api('/api/skills');
  } catch (error) {
    $('modalBody').replaceChildren(el('div', 'modal-error', error.message));
    return;
  }
  const body = $('modalBody');
  body.replaceChildren();
  body.appendChild(el('p', 'modal-lede',
    `${state.skills.length} skill playbook${state.skills.length === 1 ? '' : 's'} discovered from ${state.config ? state.config.skillsDir : 'skills/'}. The catalog is always in the system prompt; the top matches are loaded in full.`));
  const list = el('div', 'resource-list');
  if (state.skills.length === 0) {
    body.appendChild(el('p', 'empty-note', 'No skills found. Add a skills/<name>/SKILL.md file and restart.'));
    return;
  }
  for (const skill of state.skills) {
    const card = el('div', 'resource-card');
    const head = el('div', 'resource-head');
    head.append(el('span', 'resource-name', skill.name || 'unnamed'), el('span', 'resource-kind', 'SKILL.md'));
    card.appendChild(head);
    card.appendChild(el('p', 'resource-desc', skill.description || 'No description.'));
    if (Array.isArray(skill.tags) && skill.tags.length) {
      const tags = el('div', 'tag-row');
      skill.tags.forEach((tag) => tags.appendChild(el('span', 'tag', tag)));
      card.appendChild(tags);
    }
    card.appendChild(el('div', 'resource-path', skill.path || ''));
    list.appendChild(card);
  }
  body.appendChild(list);
}

async function showTools() {
  openModal('Tools');
  modalLoading('Reading the tool registry…');
  try {
    state.tools = await api('/api/tools');
  } catch (error) {
    $('modalBody').replaceChildren(el('div', 'modal-error', error.message));
    return;
  }
  const body = $('modalBody');
  body.replaceChildren();
  body.appendChild(el('p', 'modal-lede',
    `${state.tools.length} tools registered. Built-ins live in the runtime; external ToolProvider implementations are discovered through Java ServiceLoader at startup.`));
  const list = el('div', 'tool-modal-list');
  for (const tool of state.tools) {
    const details = el('details', 'tool-modal-item');
    const summary = el('summary');
    const name = el('span', 'tool-name', tool.name || 'tool');
    const badge = el('span', tool.mutating ? 'mutating-badge' : 'readonly-badge', tool.mutating ? 'writes' : 'read');
    if (!tool.mutating) badge.className = 'mutating-badge readonly-badge';
    summary.append(name, badge);
    details.appendChild(summary);
    details.appendChild(el('p', 'tool-desc', tool.description || ''));
    const schema = el('pre', 'tool-schema', JSON.stringify(tool.parameters || {}, null, 2));
    details.appendChild(schema);
    list.appendChild(details);
  }
  body.appendChild(list);
}

async function openFile(path) {
  const id = state.selectedId;
  if (!id) return;
  openModal('File preview');
  const body = $('modalBody');
  body.replaceChildren(el('p', 'modal-lede', `Reading ${path}…`));
  try {
    const data = await api(`/api/runs/${encodeURIComponent(id)}/file?path=${encodeURIComponent(path)}`);
    if (id !== state.selectedId) return;
    body.replaceChildren();
    const head = el('div', 'file-preview-head');
    const info = el('div');
    info.append(el('div', 'file-preview-path', data.path || path));
    head.appendChild(info);
    const copy = el('button', 'copy-button', 'Copy');
    copy.type = 'button';
    copy.addEventListener('click', async () => {
      try {
        await navigator.clipboard.writeText(data.content || '');
        toast('File copied to clipboard.');
      } catch (error) {
        toast('Clipboard is unavailable in this browser context.', true);
      }
    });
    head.appendChild(copy);
    body.appendChild(head);
    const pre = el('pre', 'preview-code', data.content || '(empty file)');
    body.appendChild(pre);
  } catch (error) {
    body.replaceChildren(el('div', 'modal-error', error.message));
  }
}

/* ------------------------------------------------------------------ wiring */

function wireEvents() {
  $('taskInput').addEventListener('input', updateCharCount);
  $('taskInput').addEventListener('keydown', (event) => {
    if ((event.metaKey || event.ctrlKey) && event.key === 'Enter') {
      event.preventDefault();
      startRun();
    }
  });
  $('startBtn').addEventListener('click', startRun);
  $('cancelBtn').addEventListener('click', cancelRun);
  $('forkBtn').addEventListener('click', forkRun);
  $('newRunBtn').addEventListener('click', newRun);
  $('sessionTab').addEventListener('click', () => setView('session'));
  $('traceTab').addEventListener('click', () => setView('trace'));
  $('contextBtn').addEventListener('click', () => setContextOpen(!document.body.classList.contains('context-open')));
  $('contextClose').addEventListener('click', () => setContextOpen(false));
  $('contextBackdrop').addEventListener('click', () => setContextOpen(false));
  $('traceOrderAsc').addEventListener('click', () => setTraceOrder('asc'));
  $('traceOrderDesc').addEventListener('click', () => setTraceOrder('desc'));
  if ($('traceToggleAllBtn')) {
    $('traceToggleAllBtn').addEventListener('click', toggleAllTraceTurns);
  }
  $('loadEarlierBtn').addEventListener('click', loadEarlier);
  $('howBtn').addEventListener('click', showHowItWorks);
  $('skillsBtn').addEventListener('click', showSkills);
  $('toolsBtn').addEventListener('click', showTools);
  $('memoryBtn').addEventListener('click', () => showMemory('active'));
  $('teamBtn').addEventListener('click', showTeam);
  if ($('evalsBtn')) {
    $('evalsBtn').addEventListener('click', () => showEvals());
  }
  $('teamStartToggle').addEventListener('change', (event) => {
    state.newTeamEnabled = event.target.checked;
    syncStartButton();
  });
  $('modalClose').addEventListener('click', closeModal);
  $('modalBackdrop').addEventListener('click', (event) => {
    if (event.target === $('modalBackdrop')) closeModal();
  });
  document.addEventListener('keydown', (event) => {
    if (event.key === 'Escape' && !$('modalBackdrop').classList.contains('hidden')) {
      closeModal();
    } else if (event.key === 'Escape') {
      setContextOpen(false);
    }
    if ((event.metaKey || event.ctrlKey) && event.key.toLowerCase() === 'n') {
      event.preventDefault();
      newRun();
    }
  });
  document.querySelectorAll('.example').forEach((button) => {
    button.addEventListener('click', () => {
      $('taskInput').value = button.dataset.task || '';
      updateCharCount();
      $('taskInput').focus();
      $('taskInput').scrollIntoView({ block: 'center', behavior: 'smooth' });
    });
  });
  window.addEventListener('beforeunload', stopStream);
}

async function init() {
  wireEvents();
  updateCharCount();
  renderPhases();
  renderPhaseDetail();
  setView('session');
  try {
    await loadInitial();
  } catch (error) {
    toast(`Cannot reach the agent server: ${error.message}`, true);
    showEmpty();
  }
  setInterval(refreshRuns, 8000);
}

document.addEventListener('DOMContentLoaded', init);
