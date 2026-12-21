import { spawn } from 'node:child_process';
import { EventEmitter } from 'node:events';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { pool, getSetting } from './db.js';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const WATCHER_SCRIPT = path.join(__dirname, 'win_watcher.py');

export class WindowsBridge extends EventEmitter {
  constructor() {
    super();
    this.proc = null;
    this.stopped = false;
    this.restartDelayMs = 3000;
    this.restartTimer = null;
    this.activeApp = null;
    this.openApps = [];
    this.history = [];
    this.status = 'starting';
    this.enabledCache = true;
    this.rulesCache = [];
    this.lastTriggeredRuleId = null;
    this.lastTriggeredAction = null;
    this.lastTriggerAt = 0;
  }

  async start() {
    this.stopped = false;
    this.enabledCache = Boolean(await getSetting('windows_integration_enabled', true));
    await this.reloadRulesCache();
    if (process.platform !== 'win32') {
      this.status = 'unsupported_os';
      return;
    }
    this.spawnWatcher();
  }

  async reloadRulesCache() {
    try {
      const { rows } = await pool.query('SELECT * FROM music.app_rules WHERE enabled = TRUE ORDER BY created_at ASC');
      this.rulesCache = rows;
    } catch {}
  }

  setEnabled(val) {
    this.enabledCache = Boolean(val);
  }

  spawnWatcher() {
    if (this.proc || this.stopped) return;
    try {
      this.proc = spawn('python', ['-u', WATCHER_SCRIPT], {
        stdio: ['pipe', 'pipe', 'pipe'],
        windowsHide: true
      });
      this.status = 'running';
      this.restartDelayMs = 3000;

      let buffer = '';
      this.proc.stdout.on('data', chunk => {
        buffer += chunk.toString('utf8');
        if (buffer.length > 65536) buffer = buffer.slice(-16384); // prevent unbounded growth
        let idx;
        while ((idx = buffer.indexOf('\n')) !== -1) {
          const line = buffer.slice(0, idx).trim();
          buffer = buffer.slice(idx + 1);
          if (!line) continue;
          try {
            this.handleMessage(JSON.parse(line));
          } catch {}
        }
      });

      this.proc.stderr.on('data', chunk => {
        const text = chunk.toString('utf8').trim();
        if (text) console.warn('[win_watcher]', text.slice(0, 200));
      });

      this.proc.on('exit', () => {
        this.proc = null;
        if (this.stopped) return;
        this.status = 'restarting';
        const wait = this.restartDelayMs;
        this.restartDelayMs = Math.min(30_000, this.restartDelayMs * 2);
        this.restartTimer = setTimeout(() => this.spawnWatcher(), wait);
        this.restartTimer.unref?.();
      });
    } catch (err) {
      this.status = `error: ${err.message}`;
    }
  }

  requestRefresh() {
    if (this.proc && this.proc.stdin.writable) {
      this.proc.stdin.write('snapshot\n');
    }
  }

  handleMessage(msg) {
    if (msg.type === 'snapshot') {
      if (Array.isArray(msg.apps)) this.openApps = msg.apps;
      if (msg.active) this.updateActive(msg.active);
      this.emit('state', this.getState());
    } else if (msg.type === 'active_window' && msg.active) {
      this.updateActive(msg.active);
      this.emit('state', this.getState());
    } else if (msg.type === 'open_apps' && Array.isArray(msg.apps)) {
      this.openApps = msg.apps;
      this.emit('state', this.getState());
    }
  }

  updateActive(app) {
    const prev = this.activeApp;
    this.activeApp = app;

    if (!prev || prev.processName !== app.processName || prev.windowTitle !== app.windowTitle) {
      this.history.unshift({
        processName: app.processName,
        windowTitle: app.windowTitle,
        category: app.category,
        isFullscreen: Boolean(app.isFullscreen),
        timestamp: app.timestamp || Date.now()
      });
      if (this.history.length > 25) this.history.length = 25;
    }

    this.evaluateRules(app);
  }

  async simulateActiveApp(app) {
    const normalized = {
      pid: app.pid || 0,
      processName: app.processName || 'Simulated.exe',
      exePath: app.exePath || '',
      windowTitle: app.windowTitle || app.processName || 'Simulated Window',
      category: app.category || 'other',
      isFullscreen: Boolean(app.isFullscreen),
      timestamp: Date.now(),
      simulated: true
    };
    this.activeApp = normalized;
    this.history.unshift(normalized);
    if (this.history.length > 25) this.history.length = 25;
    this.evaluateRules(normalized);
    this.emit('state', this.getState());
    return normalized;
  }

  // Zero-DB-query in-memory rule matcher (< 0.05ms on every Alt-Tab!)
  evaluateRules(app) {
    if (!this.enabledCache || !app) return null;

    const procLow = (app.processName || '').toLowerCase();
    const titleLow = (app.windowTitle || '').toLowerCase();
    const catLow = (app.category || '').toLowerCase();

    let matched = null;
    for (const rule of this.rulesCache) {
      const val = (rule.match_value || '').toLowerCase().trim();
      if (!val) continue;
      if (rule.match_type === 'process' && procLow === val) { matched = rule; break; }
      if (rule.match_type === 'title' && titleLow.includes(val)) { matched = rule; break; }
      if (rule.match_type === 'category' && catLow === val) { matched = rule; break; }
    }

    if (matched) {
      const now = Date.now();
      if (this.lastTriggeredRuleId === matched.id && now - this.lastTriggerAt < 3000) return null;
      this.lastTriggeredRuleId = matched.id;
      this.lastTriggeredAction = matched.action;
      this.lastTriggerAt = now;
      const event = {
        ruleId: matched.id,
        label: matched.label,
        action: matched.action,
        targetPlaylistId: matched.target_playlist_id || '',
        targetVolume: matched.target_volume,
        app
      };
      this.emit('rule_triggered', event);
      return event;
    }

    if (this.lastTriggeredRuleId) {
      const prevAction = this.lastTriggeredAction;
      this.lastTriggeredRuleId = null;
      this.lastTriggeredAction = null;
      if (prevAction === 'duck' || prevAction === 'pause') {
        this.emit('rule_cleared', { previousAction: prevAction, app });
      }
    }
    return null;
  }

  getState() {
    return {
      status: this.status,
      enabled: this.enabledCache,
      activeApp: this.activeApp,
      openApps: this.openApps,
      history: this.history.slice(0, 12),
      activeRuleId: this.lastTriggeredRuleId
    };
  }

  stop() {
    this.stopped = true;
    if (this.restartTimer) {
      clearTimeout(this.restartTimer);
      this.restartTimer = null;
    }
    if (this.proc) {
      try { this.proc.kill(); } catch {}
      this.proc = null;
    }
  }
}
