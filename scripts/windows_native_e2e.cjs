'use strict';

// Run with Node 22+ and Git for Windows. No JDK or running server needed.
//   node scripts/windows_native_e2e.cjs <path-to-poco.exe> [--live] [--browser]
// Default: isolated offline projects and two real gateway processes.
// --live uses the configured HTTPS Anthropic model and may incur provider charges.
// --browser additionally requires --live, Chrome and playwright-core on NODE_PATH.
//   npm install --prefix build/windows-e2e --ignore-scripts playwright-core
//   $env:NODE_PATH = (Resolve-Path build/windows-e2e/node_modules).Path
// Only generated data is used. No application code or simulated API is loaded.
const assert = require('node:assert/strict');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { spawnSync } = require('node:child_process');
const { randomBytes } = require('node:crypto');
const { createServer } = require('node:net');
const { setTimeout: delay } = require('node:timers/promises');

const [binary, ...flags] = process.argv.slice(2);
const live = flags.includes('--live');
const browser = flags.includes('--browser');
const read = file => fs.readFileSync(file, 'utf8');
const json = file => JSON.parse(read(file));
const nonce = () => randomBytes(5).toString('hex').toUpperCase();

async function eventually(check, description, timeout = 12_000) {
  const end = Date.now() + timeout;
  do {
    if (await check()) return;
    await delay(200);
  } while (Date.now() < end);
  throw Error('Timed out waiting for ' + description);
}

async function availablePort() {
  const server = createServer();
  await new Promise((resolve, reject) =>
    server.once('error', reject).listen(0, '127.0.0.1', resolve));
  const { port } = server.address();
  await new Promise(resolve => server.close(resolve));
  return String(port);
}

function profile(root, name) {
  const home = path.join(root, name);
  const config = path.join(home, '.claude');
  const tmp = path.join(home, '临时 目录');
  const local = path.join(home, 'AppData', 'Local');
  const roaming = path.join(home, 'AppData', 'Roaming');
  for (const dir of [config, tmp, local, roaming]) fs.mkdirSync(dir, { recursive: true });
  const inherited = /^(comspec|path|pathext|programfiles.*|programw6432|systemroot|systemdrive|programdata|windir|os|processor_.*|number_of_processors)$/i;
  const env = {
    ...Object.fromEntries(Object.entries(process.env).filter(([key]) => inherited.test(key))),
    HOME: home, USERPROFILE: home, HOMEDRIVE: home.slice(0, 2), HOMEPATH: home.slice(2),
    APPDATA: roaming, LOCALAPPDATA: local, TEMP: tmp, TMP: tmp, CLAUDE_CONFIG_DIR: config,
    GIT_CONFIG_GLOBAL: path.join(home, '.gitconfig'), GIT_CONFIG_NOSYSTEM: '1',
    GIT_TERMINAL_PROMPT: '0', NO_BROWSER: '1', DISABLE_AUTOUPDATER: '1',
    DISABLE_TELEMETRY: '1', CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC: '1',
    CLAUDE_CODE_SUBPROCESS_ENV_SCRUB: '1',
  };
  fs.writeFileSync(path.join(config, 'settings.json'), JSON.stringify({
    permissions: { deny: ['Bash', 'PowerShell', 'WebFetch', 'WebSearch', 'Agent', 'Task',
      'NotebookEdit', 'Write', 'Skill', 'CronCreate', 'CronDelete', 'RemoteTrigger'] },
  }));
  return { config, env };
}

function execute(bin, args, cwd, env, timeout = 25_000) {
  const child = spawnSync(bin, args, {
    cwd, env, encoding: 'utf8', windowsHide: true, input: '', timeout,
    maxBuffer: 4 * 1024 * 1024,
  });
  // Gateway output contains a bearer URL. Never print raw streams in test logs.
  if (child.error) throw child.error;
  assert.equal(child.status, 0, path.basename(bin) + ' ' + args[0] + ' failed');
  return child.stdout;
}

function gateway(exe, cwd, user) {
  const record = path.join(user.config, 'web-gateway.json');
  const run = (...args) => execute(exe, ['web', ...args], cwd, user.env);
  return {
    start: async () => {
      user.env.CLAUDE_WEB_PORT = await availablePort();
      run('-d');
      const info = json(record);
      const url = new URL(info.url);
      assert.equal(url.port, user.env.CLAUDE_WEB_PORT);
      assert.ok(['127.0.0.1', 'localhost', '[::1]'].includes(url.hostname));
      assert.ok(run('status').includes(String(info.pid)));
      return info;
    },
    restart: () => { run('restart'); return json(record); },
    stop: () => {
      if (fs.existsSync(record)) run('stop');
      assert.ok(!fs.existsSync(record), 'Gateway record survived stop');
      assert.ok(!fs.readdirSync(user.config).some(name => name.endsWith('.stop')));
    },
  };
}

async function lifecycle(exe, root) {
  const repo = path.join(root, '项目 🌿');
  const subdir = path.join(repo, '子目录');
  fs.mkdirSync(subdir, { recursive: true });
  const a = profile(root, '用户 甲');
  const b = profile(root, '用户 乙');
  execute('git.exe', ['init', '-q'], repo, a.env);
  const main = gateway(exe, repo, a);
  const peer = gateway(exe, subdir, b);
  const config = path.join(repo, '.claude');
  const lease = path.join(config, 'scheduled_tasks.lock');
  const tasks = path.join(config, 'scheduled_tasks.json');
  const owner = () => fs.existsSync(lease) && json(lease).pid;
  const clean = () => assert.ok(!fs.existsSync(config), 'Idle gateway wrote to the project');
  try {
    const first = await main.start();
    await delay(1300);
    clean();
    const next = main.restart();
    assert.notEqual(first.pid, next.pid);
    clean();
    main.stop();
    clean();
    console.log('PASS  Empty workspace stays clean across start, restart and stop');

    const host = await main.start();
    // A disabled entry exercises discovery and locking without running a job.
    const fixture = JSON.stringify({ tasks: [{
      id: 'inactive', enabled: false, recurring: true, prompt: 'Disabled test entry',
      cron: '0 1 1 1 *', createdAt: Date.now(),
    }] });
    fs.mkdirSync(config);
    fs.writeFileSync(tasks, fixture);
    await eventually(() => owner() === host.pid, 'first durable file to be discovered');
    await peer.start();
    assert.equal(owner(), host.pid);
    assert.ok(!fs.existsSync(path.join(subdir, '.claude')), 'Duplicate lease below Git root');
    peer.stop();
    assert.equal(owner(), host.pid);
    const follower = await peer.start();
    main.stop();
    await eventually(() => owner() === follower.pid, 'lease handoff');
    peer.stop();
    assert.ok(!fs.existsSync(lease), 'Stale lease survived gateway stop');
    assert.equal(read(tasks), fixture);
    console.log('PASS  Two profiles share one project lease and hand off ownership');
  } finally {
    try { peer.stop(); } finally { main.stop(); }
  }
}

function liveProfile(root, name) {
  const user = profile(root, name);
  for (const key of ['ANTHROPIC_BASE_URL', 'ANTHROPIC_MODEL', 'ANTHROPIC_AUTH_TOKEN',
    'ANTHROPIC_API_KEY', 'ANTHROPIC_DEFAULT_HAIKU_MODEL', 'ANTHROPIC_DEFAULT_SONNET_MODEL',
    'ANTHROPIC_DEFAULT_OPUS_MODEL']) {
    if (process.env[key]) user.env[key] = process.env[key];
  }
  assert.ok(user.env.ANTHROPIC_MODEL && (user.env.ANTHROPIC_AUTH_TOKEN || user.env.ANTHROPIC_API_KEY),
    'Set ANTHROPIC_MODEL and a provider credential before using --live');
  if (user.env.ANTHROPIC_BASE_URL) {
    assert.equal(new URL(user.env.ANTHROPIC_BASE_URL).protocol, 'https:');
  }
  return user;
}

function liveCli(exe, root) {
  const user = liveProfile(root, '终端用户');
  const cwd = path.join(root, '订单 盘点 🌿');
  fs.mkdirSync(cwd);
  const id = nonce();
  const filename = path.join(cwd, '盘点记录.txt');
  const initial = '批次号 ' + id + '\r\nA 17\r\nA 5\r\nB 41\r\n';
  fs.writeFileSync(filename, initial);
  const turn = (prompt, ...args) => {
    const out = execute(exe, ['-p', prompt, '--output-format', 'stream-json', '--verbose',
      '--strict-mcp-config', '--tools=Read', '--max-turns', '4', ...args], cwd, user.env, 120_000);
    const frames = out.trim().split(/\r?\n/).map(line => JSON.parse(line));
    const result = frames.findLast(row => row.type === 'result');
    assert.ok(result?.session_id && !result.is_error);
    const calls = frames.flatMap(row => row.message?.content ?? [])
      .filter(part => part?.type === 'tool_use').map(part => part.name);
    return { session: result.session_id, text: result.result.trim(), calls };
  };
  const first = turn('请用 Read 读取当前项目中的“盘点记录.txt”，仅回复批次号、斜线和 A 类件数之和，格式如 TEST/99。');
  assert.ok(first.calls.includes('Read'));
  assert.equal(first.text, id + '/22');
  const resumed = turn('不要调用工具，仅返回之前对话中的批次号。', '--continue');
  assert.equal(resumed.session, first.session);
  assert.deepEqual(resumed.calls, []);
  assert.equal(resumed.text, id);
  assert.equal(read(filename), initial);
  console.log('PASS  Real model read Chinese file, calculated sum and resumed in another process');
}

async function liveBrowser(exe, root) {
  const { chromium } = require('playwright-core');
  const user = liveProfile(root, '网页用户');
  const chrome = profile(root, '浏览器');
  const cwd = path.join(root, '交接 项目 🌱');
  const filename = path.join(cwd, '交接 记录.txt');
  const original = '订单 ' + nonce() + '\r\n状态：待处理\r\n备注：保留这行 🌿\r\n';
  fs.mkdirSync(cwd);
  fs.writeFileSync(filename, original);
  execute('git.exe', ['init', '-q'], cwd, user.env);
  const web = gateway(exe, cwd, user);
  const instance = await chromium.launch({ channel: 'chrome', headless: true, env: chrome.env });
  try {
    const info = await web.start();
    const page = await instance.newPage({ locale: 'zh-CN' });
    const button = name => page.getByRole('button', { name, exact: true }).last();
    const text = () => page.locator('body').innerText();
    const changes = target => target.getByRole('button', { name: /查看 .*交接 记录\.txt 的改动/ });
    const ask = async (title) => {
      const input = page.getByRole('textbox', { name: '消息输入框' }).first();
      await input.fill(title + '：第一步直接用 Read 读取绝对路径「' + filename +
        '」，第二步仅用 Edit 将“待处理”替换为“已复核”。不要搜索，不改变其他内容。被拒绝则停止，成功后只回复 OK。');
      await input.press('Enter');
      await button('允许一次').waitFor({ timeout: 90_000 });
      const proposal = await text();
      assert.ok(proposal.replaceAll('/', '\\').includes('正在编辑文件 · ' + filename),
        'Expected a file edit approval');
      assert.equal(read(filename), original);
    };

    await page.goto(info.url);
    await button('添加工作区').click();
    await button('添加目录').click();
    await button('编辑路径').click();
    const location = page.getByRole('textbox', { name: '编辑路径' }).first();
    await location.fill(cwd);
    await location.press('Enter');
    await page.getByText(path.basename(cwd), { exact: true }).first().waitFor();
    await button('打开').click();
    await button('创建项目').click();
    await page.getByText(/已创建项目/).first().waitFor();
    await ask('交接复核');
    await button('拒绝').click();
    await eventually(async () => (await text()).includes('文件修改未完成'), 'denied edit summary');
    assert.equal(read(filename), original);
    assert.ok(!(await text()).includes('修改了文件'));
    assert.equal(await changes(page).count(), 0);
    console.log('PASS  Denied edit left the original bytes intact and no changes card');
    await ask('重新申请交接复核，请再次向我申请编辑授权');
    await button('允许一次').click();
    const expected = original.replace('待处理', '已复核');
    await eventually(async () => read(filename) === expected && await changes(page).count() === 1,
      'approved edit and UI confirmation', 90_000);
    await page.close();
    const restarted = web.restart();
    const reopened = await instance.newPage({ locale: 'zh-CN' });
    await reopened.goto(restarted.url);
    await reopened.getByText(/交接复核|交接.*记录|复核.*订单/).first().click();
    await eventually(async () => {
      const history = await reopened.locator('body').innerText();
      return history.includes('文件修改未完成') && await changes(reopened).count() === 1;
    }, 'both decisions after gateway restart');
    await changes(reopened).click();
    await eventually(async () => {
      const diff = (await reopened.locator('body').innerText()).replace(/\s+/g, '');
      return diff.includes('状态：待处理') && diff.includes('状态：已复核');
    }, 'original and replacement lines in the diff viewer');
    assert.equal(read(filename), expected);
    console.log('PASS  Chrome approved retry and reopened the correct diff after restart');
  } finally {
    try { await instance.close(); } finally { web.stop(); }
  }
}

async function main() {
  assert.ok(binary && flags.every(flag => ['--live', '--browser'].includes(flag)),
    'Usage: node scripts/windows_native_e2e.cjs <poco.exe> [--live] [--browser]');
  assert.equal(process.platform, 'win32');
  assert.ok(!browser || live, 'Browser tests require explicit --live');
  if (browser) require.resolve('playwright-core');
  const exe = fs.realpathSync(binary);
  assert.equal(path.extname(exe).toLowerCase(), '.exe');
  const temp = fs.realpathSync(os.tmpdir());
  const root = fs.mkdtempSync(path.join(temp, 'poco-win-e2e-'));
  try {
    await lifecycle(exe, root);
    if (live) liveCli(exe, root);
    if (browser) await liveBrowser(exe, root);
  } finally {
    const resolved = fs.realpathSync(root);
    if (path.dirname(resolved) === temp && /^poco-win-e2e-[\w-]{6}$/.test(path.basename(resolved))) {
      fs.rmSync(resolved, { recursive: true, force: true, maxRetries: 4 });
    }
  }
}

main().catch(error => {
  const message = String(error.message).split('\n')[0].replace(/https?:\/\/\S+/gi, '[endpoint]');
  console.error('FAIL ', message);
  process.exitCode = 1;
});
