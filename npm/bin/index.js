#!/usr/bin/env node
'use strict';
/*
 * @wyrdsekai/codezaiku-mcp — starts CodeZaiku's MCP server (`codezaiku mcp`) over stdio, so any MCP client
 * can run it with `npx @wyrdsekai/codezaiku-mcp`.
 *
 * There is no Java in this package. It finds an installed CodeZaiku and starts it; failing that it fetches the
 * release this version names from GitHub, checks it against the release's own SHA256SUMS (no sums, no install),
 * unpacks it under ~/.codezaiku/launcher, and starts it. With Java 21 or newer on the machine that is the small
 * tarball; without it, the build for this platform that carries its own runtime (linux, macOS and Windows, x64 and
 * arm64 where the release has them). A release with no such build prints the install one-liner and exits 1.
 *
 * An install older than this launcher's release is not what answers unless its person chose so: the client fetches the newest
 * launcher each time, and an install of 0.3.25 or earlier stays on its version, while its own update replaces files under running
 * programs. So when the person set neither check nor off (CODEZAIKU_UPDATE, in the environment or the settings file), this launcher
 * starts its own copy of its release, fetched into its cache as for a machine with no install, and says so on stderr. With check or
 * off, or when its own copy cannot be fetched, the install is started as it is.
 *
 * stdout is the MCP stream and nothing else is ever written to it. Every message here goes to stderr.
 *
 *   CODEZAIKU_PREFIX          where the one-line installer put the program (default ~/.local, or %LOCALAPPDATA%\Programs)
 *   CODEZAIKU_UPDATE          check or off: an older install is started as it is
 *   CODEZAIKU_DOWNLOAD_BASE   test hook: fetch the tarball and SHA256SUMS from here instead of GitHub
 */
const fs = require('fs');
const os = require('os');
const path = require('path');
const crypto = require('crypto');
const { spawn, spawnSync } = require('child_process');
const { pipeline } = require('stream/promises');
const { Readable } = require('stream');

const TOOL = 'codezaiku';
const TITLE = 'CodeZaiku';
const ENV = 'CODEZAIKU';
const REPO = 'Wyrdsekai/codezaiku';
const SITE = 'https://codezaiku.org';
const VERSION = require('../package.json').version;
/** The release this launcher starts: the package version without an npm-only suffix (0.1.6-1 is the launcher, 0.1.6 the release). */
const RELEASE = VERSION.replace(/-.*$/, '');
const WIN = process.platform === 'win32';
const HOME = os.homedir();
/**
 * Windows looks for a program named without its folder in the folder this is started from before its own, and an agent starts this in a
 * project: no program is taken from there. The system's own are named whole, and Java is looked for on the PATH alone.
 */
const system = (name) => (WIN ? path.join(process.env.SystemRoot || 'C:\\Windows', 'System32', `${name}.exe`) : name);
function onPath(name) {
  if (!WIN) return name;
  const dirs = (process.env.PATH || '').split(path.delimiter).map((d) => d.replace(/"/g, '')).filter((d) => path.isAbsolute(d));
  return dirs.map((d) => path.join(d, `${name}.exe`)).find(runnable) || null;
}

function say(message) { process.stderr.write(`${TOOL}-mcp: ${message}\n`); }

/** What the program's check for a newer version sends, and why: said when this launcher installs it, on stderr, where the client keeps it. */
const NOTICE = 'CodeZaiku checks codezaiku.org for a newer version once a day (sooner only to try again after a check that failed), and when you run codezaiku update. The check sends the version you run and your system (such as Linux on x64). When the site does not answer, and once a week, GitHub is asked for the latest release as well. When CodeZaiku is installed, when it updates, and once a month after that, the check to codezaiku.org also sends a random id made for this install, at most once a day. The site notes the country the request came from and keeps it with the id. It does not keep your IP address: the web server\'s log holds a shortened address, enough for the country, for 14 days. We count installs in use by version, system and country to know which versions and systems to keep supporting and how fast a fix reaches people. Nothing of your projects, your models or your jobs is sent. To turn the count off: codezaiku config set install_count off (or set DO_NOT_TRACK=1).';

/** The program's start script inside an unpacked release folder. */
function startScript(dir) { return path.join(dir, 'bin', WIN ? `${TOOL}.bat` : TOOL); }
function runnable(p) { try { return p && fs.statSync(p).isFile(); } catch (e) { return false; } }

/** An installed CodeZaiku: the installer's prefix, PATH, the known roots, then this launcher's own cache. */
function installed() {
  const found = [];
  const prefix = process.env[`${ENV}_PREFIX`];
  if (prefix) {
    if (WIN) found.push(startScript(path.join(prefix, TOOL)));
    else found.push(path.join(prefix, 'bin', TOOL), startScript(path.join(prefix, 'share', TOOL)));
  }
  const names = WIN ? [`${TOOL}.bat`, `${TOOL}.cmd`, `${TOOL}.exe`] : [TOOL];
  for (const dir of (process.env.PATH || '').split(path.delimiter)) {
    if (!dir) continue;
    for (const n of names) found.push(path.join(dir, n));
  }
  if (WIN) {
    if (process.env.LOCALAPPDATA) found.push(startScript(path.join(process.env.LOCALAPPDATA, 'Programs', TOOL)));
  } else {
    found.push(path.join(HOME, '.local', 'bin', TOOL), path.join('/usr/local/bin', TOOL), path.join('/usr/bin', TOOL), startScript(path.join('/opt', TOOL)));
  }
  found.push(startScript(path.join(cacheRoot(), `${TOOL}-${RELEASE}`, TOOL)));
  return found.find(runnable) || null;
}

function cacheRoot() { return path.join(HOME, `.${TOOL}`, 'launcher'); }

/**
 * The folder of the version an install runs: the one its pointer names (`current`, a link to versions/<version>, or
 * `current.txt` on Windows), as installs keep their versions side by side; else the root itself (the first layout).
 */
function versionHome(root) {
  try { return path.resolve(root, fs.readlinkSync(path.join(root, 'current'))); } catch (e) { /* no link */ }
  try { const v = fs.readFileSync(path.join(root, 'current.txt'), 'utf8').trim(); if (v) return path.join(root, 'versions', v); } catch (e) { /* no file */ }
  return fs.existsSync(path.join(root, 'lib')) ? root : null;
}

/**
 * The version an installed program is, read off the jar of the version its start script runs: through the installer's wrapper
 * (`exec "<root>/bin/<tool>" "$@"`) first, the root it names; else the folder above the script's bin/. Null when it cannot be told
 * without starting it. The wrapper comes first because the folder above its bin/ is ~/.local or /usr/local, which often have a lib/
 * of their own: that was taken for the program's, and the version was unknown (as ResearchZosho's launcher found).
 */
function installedVersion(script) {
  let root = path.resolve(path.dirname(script), '..');
  try {
    const m = /exec "([^"]+)\/bin\/[^"/]+"/.exec(fs.readFileSync(script, 'utf8'));
    if (m && path.isAbsolute(m[1])) root = m[1];
  } catch (e) { return null; }
  const home = versionHome(root);
  if (!home) return null;
  try {
    const re = new RegExp(`^(?:${TOOL}|librarian|core)-(\\d+\\.\\d+\\.\\d+)\\.jar$`);
    for (const f of fs.readdirSync(path.join(home, 'lib'))) { const m = re.exec(f); if (m) return m[1]; }
  } catch (e) { /* not a layout we know */ }
  return null;
}

/** Whether version a is older than b, each part compared as a number. */
function older(a, b) {
  const x = a.split('.').map(Number), y = b.split('.').map(Number);
  for (let i = 0; i < 3; i++) if ((x[i] || 0) !== (y[i] || 0)) return (x[i] || 0) < (y[i] || 0);
  return false;
}

/** The program's home: ~/.codezaiku, or ~/.codeplane where only that one exists (an install from before the rename), as the program reads it. */
function stateHome() {
  const now = path.join(HOME, `.${TOOL}`), was = path.join(HOME, '.codeplane');
  try { if (!fs.statSync(now).isDirectory()) throw new Error(); } catch (e) { try { if (fs.statSync(was).isDirectory()) return was; } catch (e2) { /* neither */ } }
  return now;
}

/** A settings file's key, as the program reads it: case, dots and hyphens aside, with or without the CODEZAIKU_ in front. */
function settingKey(k) {
  const n = k.trim().toUpperCase().replace(/[.-]/g, '_');
  return n.startsWith(`${ENV}_`) ? n : `${ENV}_${n}`;
}

/**
 * The update setting the person made, as the program reads it: the environment's CODEZAIKU_UPDATE, else the key that is exactly that
 * setting (update, CODEZAIKU_UPDATE, codezaiku.update) in the settings file ($CODEZAIKU_CONFIG, else ~/.codezaiku/config, else
 * /etc/codezaiku/config), its last line winning. 'auto', 'check', 'off' or another word (which the program takes for check); '' when
 * none was made.
 */
function updateSetting() {
  const env = (process.env[`${ENV}_UPDATE`] || '').trim();
  if (env) return env.toLowerCase();
  const own = process.env[`${ENV}_CONFIG`] || path.join(stateHome(), 'config');
  let text = null;
  for (const f of [own, path.join('/etc', TOOL, 'config')]) {
    try { text = fs.readFileSync(f, 'utf8'); break; } catch (e) { /* the next */ }
  }
  if (text == null) return '';
  let set = '';
  for (const raw of text.split(/\r?\n/)) {
    const line = raw.trim();
    if (!line || line.startsWith('#')) continue;
    const eq = line.indexOf('=');
    if (eq < 0 || settingKey(line.slice(0, eq)) !== `${ENV}_UPDATE`) continue;
    let v = line.slice(eq + 1).trim();
    if (v.length >= 2 && ((v[0] === '"' && v.endsWith('"')) || (v[0] === "'" && v.endsWith("'")))) v = v.slice(1, -1);
    set = v.trim().toLowerCase();
  }
  return set;
}

/** The major version of the java on PATH, or 0. */
function javaMajor() {
  const java = onPath('java');
  if (!java) return 0;
  const r = spawnSync(java, ['-version'], { encoding: 'utf8', windowsHide: true });
  if (r.error || r.status !== 0) return 0;
  const m = /version "(\d+)/.exec(`${r.stderr}${r.stdout}`);
  return m ? parseInt(m[1], 10) : 0;
}

/**
 * Fetch to a file, streamed: a 60 MB runtime build never sits in memory whole. A server that has not begun to answer in 20 seconds is
 * given up on, so a network that hangs does not keep the client waiting for a program that never starts.
 */
async function fetchTo(url, file) {
  const stop = new AbortController();
  const timer = setTimeout(() => stop.abort(), 20000);
  let r;
  try { r = await fetch(url, { redirect: 'follow', signal: stop.signal }); }
  catch (e) { throw new Error(stop.signal.aborted ? `no answer from ${url} in 20 seconds` : `${e.message} for ${url}`); }
  finally { clearTimeout(timer); }
  if (!r.ok || !r.body) throw new Error(`HTTP ${r.status} for ${url}`);
  await pipeline(Readable.fromWeb(r.body), fs.createWriteStream(file));
}

/** The sha256 SHA256SUMS lists for a bare file name, or null. */
function expectedSum(sums, name) {
  for (const line of sums.split(/\r?\n/)) {
    const m = /^([0-9a-f]{64})\s+\*?(?:\.\/)?(.+?)\s*$/.exec(line);
    if (m && m[2] === name) return m[1];
  }
  return null;
}

/** The release's name for a build with its own runtime on this machine, or null where there is none. */
function platformBuild() {
  const os = { linux: 'linux', darwin: 'macos', win32: 'windows' }[process.platform];
  const arch = { x64: 'x64', arm64: 'arm64' }[process.arch];
  if (!os || !arch || (os === 'windows' && arch !== 'x64')) return null;
  return `${os}-${arch}`;
}

/** Fetch, check and unpack the release this launcher names, with no install on the machine; returns the start script, or ends here. */
async function download() {
  try { return await fetchRelease(); }
  catch (e) {
    say(e.message);
    say(e.noJava ? `Install ${TITLE} itself and this launcher will start it:  ${SITE}` : `Or install ${TITLE} itself:  ${SITE}`);
    process.exit(1);
  }
}

/** This launcher's own copy of its release: the one unpacked in its cache, or fetched there now. Throws with the reason when it cannot. */
async function ownCopy() {
  const script = startScript(path.join(cacheRoot(), `${TOOL}-${RELEASE}`, TOOL));
  return runnable(script) ? script : fetchRelease();
}

/** Fetch, check and unpack the release this launcher names; returns the start script. Throws with a plain reason; nothing is kept then. */
async function fetchRelease() {
  const major = javaMajor();
  const noJava = major ? `java ${major} found; ${TITLE} needs Java 21 or newer.` : `java not found; ${TITLE} needs Java 21 or newer on PATH (https://adoptium.net).`;
  const base = process.env[`${ENV}_DOWNLOAD_BASE`] || `https://github.com/${REPO}/releases/download/v${RELEASE}`;
  let tar = `${TOOL}-${RELEASE}.tar.gz`;
  if (major < 21) {
    const build = platformBuild();
    if (!build) throw Object.assign(new Error(noJava), { noJava: true });
    tar = `${TOOL}-${RELEASE}-${build}.tar.gz`;
    say(`${noJava} Fetching the ${build} build that carries its own runtime.`);
  }
  const root = cacheRoot();
  const dest = path.join(root, `${TOOL}-${RELEASE}`);
  const part = path.join(root, `.part-${process.pid}`);
  fs.mkdirSync(part, { recursive: true });
  try {
    say(`fetching ${tar} from ${base}`);
    try { await fetchTo(`${base}/${tar}`, path.join(part, tar)); }
    catch (e) {
      if (major < 21 && /HTTP 404/.test(e.message)) throw new Error(`this release has no build with its own runtime for this machine (${e.message}); install Java 21 or newer (https://adoptium.net)`);
      throw e;
    }
    let sums;
    try { await fetchTo(`${base}/SHA256SUMS`, path.join(part, 'SHA256SUMS')); sums = fs.readFileSync(path.join(part, 'SHA256SUMS'), 'utf8'); }
    catch (e) { throw new Error(`no SHA256SUMS in the release (${e.message}). Refusing to install something unchecked`); }
    const want = expectedSum(sums, tar);
    if (!want) throw new Error(`${tar} is not listed in SHA256SUMS`);
    const got = crypto.createHash('sha256').update(fs.readFileSync(path.join(part, tar))).digest('hex');
    if (got !== want) throw new Error(`checksum mismatch for ${tar}. Refusing to install\n  expected ${want}\n  got      ${got}`);
    say('checksum verified');
    const x = spawnSync(system('tar'), ['xzf', path.join(part, tar), '-C', part], { encoding: 'utf8', windowsHide: true });
    if (x.error || x.status !== 0) throw new Error(`could not unpack ${tar}: ${x.error ? x.error.message : x.stderr}`);
    fs.rmSync(path.join(part, tar), { force: true });
    fs.rmSync(dest, { recursive: true, force: true });
    fs.renameSync(part, dest);
    if (!WIN) fs.chmodSync(startScript(path.join(dest, TOOL)), 0o755);
  } catch (e) {
    fs.rmSync(part, { recursive: true, force: true });
    throw e;
  }
  say(`installed ${dest}`);
  process.stderr.write(`\n${NOTICE}\nWhat is kept, and for how long: ${SITE}/privacy.html\n\n`);
  return startScript(path.join(dest, TOOL));
}

function run(script, args) {
  const child = WIN
    ? spawn(system('cmd'), ['/d', '/s', '/c', `""${script}" ${args.join(' ')}"`], { stdio: 'inherit', windowsHide: true, windowsVerbatimArguments: true })   // /s strips the outer pair of quotes
    : spawn(script, args, { stdio: 'inherit' });
  for (const sig of ['SIGINT', 'SIGTERM', 'SIGHUP']) {
    try { process.on(sig, () => { try { child.kill(sig); } catch (e) { /* already gone */ } }); } catch (e) { /* not on this platform */ }
  }
  child.on('error', (e) => { say(`could not start ${script}: ${e.message}`); process.exit(1); });
  child.on('exit', (code, signal) => process.exit(code == null ? (signal ? 1 : 0) : code));
}

(async () => {
  const args = process.argv.slice(2);
  if (args[0] === '--help' || args[0] === '-h') {
    process.stderr.write(`usage: npx @wyrdsekai/${TOOL}-mcp\nStarts \`${TOOL} mcp\` (the MCP server over stdio), installing ${TITLE} ${RELEASE} first when it is not on this machine.\n`);
    process.exit(0);
  }
  if (args[0] === '--version') { process.stderr.write(`${TOOL}-mcp ${VERSION}\n`); process.exit(0); }
  let script = installed();
  if (script) {
    const v = installedVersion(script);
    const behind = !!v && older(v, RELEASE);
    // the client fetched this launcher as the newest; an older install would answer in its place and stay on its version, unless its
    // person chose that (check or off): otherwise the launcher starts its own copy of its release
    const setting = behind ? updateSetting() : '';
    let own = null;
    if (behind && (setting === '' || setting === 'auto')) {
      try { own = await ownCopy(); }
      catch (e) { say(`could not fetch ${TITLE} ${RELEASE} (${e.message}); starting the installed ${v} instead`); }
    }
    if (own) {
      say(`the installed ${TITLE} is ${v}, older than ${RELEASE}: starting this launcher's own copy of ${RELEASE} instead (${own} mcp). \`${TOOL} update now\` brings the install up to date. To have this launcher start the install as it is, set CODEZAIKU_UPDATE to check`);
      script = own;
    } else {
      say(`starting ${script} mcp${v ? ` (${TITLE} ${v})` : ''}`);
      if (behind) say(`note: the installed ${TITLE} is ${v}, this launcher starts ${RELEASE}; \`${TOOL} update now\` brings the install up to date`);
    }
  } else script = await download();
  run(script, ['mcp', ...args]);
})().catch((e) => { say(e.message); process.exit(1); });
