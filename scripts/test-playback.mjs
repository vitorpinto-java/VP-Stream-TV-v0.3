// Real browser smoke test. Uses the WebApp login; never logs account credentials.
import fs from 'node:fs/promises';
import path from 'node:path';
import os from 'node:os';
import { spawn, spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const base = process.env.VP_TEST_URL || 'http://127.0.0.1:9099';
const target = new URL(base);
const local = ['127.0.0.1', 'localhost'].includes(target.hostname);
const publicApp = target.origin === 'https://tv.webvp.pt';
if ((!local && !publicApp) || target.username || target.password || target.pathname !== '/' || target.search || target.hash)
  throw new Error('Este teste aceita apenas a WebApp local ou https://tv.webvp.pt.');
const outputPrefix = process.env.VP_TEST_REPORT || (target.protocol === 'https:' ? 'playback-https' : 'playback');
if (!/^[a-z0-9-]{1,60}$/.test(outputPrefix)) throw new Error('Nome de relatório inválido.');
const observationMs = Number(process.env.VP_TEST_DURATION_MS || 4000);
if (!Number.isInteger(observationMs) || observationMs < 1000 || observationMs > 60000)
  throw new Error('A duração de observação deve estar entre 1000 e 60000 ms.');
const properties = Object.fromEntries((await fs.readFile(path.join(root, 'src/main/resources/application.properties'), 'utf8'))
  .split(/\r?\n/).filter(line => line.includes('=') && !line.trimStart().startsWith('#'))
  .map(line => { const i = line.indexOf('='); return [line.slice(0, i).trim(), line.slice(i + 1).trim()]; }));
const resolveProperty = value => value.replace(/\$\{([^}:]+):([^}]*)\}/g, (_, key, fallback) => process.env[key] || fallback);
const login = {
  user: process.env.SPRING_SECURITY_USER_NAME || resolveProperty(properties['spring.security.user.name']),
  password: process.env.SPRING_SECURITY_USER_PASSWORD || resolveProperty(properties['spring.security.user.password'])
};
const chromePath = process.env.CHROME_PATH || 'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe';
const tempRoot = await fs.realpath(os.tmpdir());
const profile = await fs.mkdtemp(path.join(tempRoot, 'vp-stream-tv-browser-'));
const outputDirectory = path.join(root, 'docs', 'validation');
await fs.mkdir(outputDirectory, { recursive: true });
const chrome = spawn(chromePath, [
  '--headless=new', '--remote-debugging-port=0', '--remote-debugging-address=127.0.0.1',
  `--user-data-dir=${profile}`, '--no-first-run', '--no-default-browser-check',
  '--disable-background-networking', '--autoplay-policy=no-user-gesture-required',
  '--mute-audio', '--window-size=1440,1000', 'about:blank'
], { windowsHide: true, stdio: 'ignore' });
let exited = false;
chrome.on('exit', () => { exited = true; });
let launchError;
chrome.on('error', error => { launchError = error; });
const delay = milliseconds => new Promise(resolve => setTimeout(resolve, milliseconds));
async function until(check, timeout = 45000) {
  const end = Date.now() + timeout;
  while (Date.now() < end) {
    const result = await check();
    if (result) return result;
    await delay(250);
  }
  throw new Error('Tempo de espera esgotado durante o teste do navegador.');
}
let socket, session, sequence = 0;
const waiting = new Map();
const network = [];
let insecureRequests = 0;
const report = { testedAt: new Date().toISOString(), browser: 'Chrome headless', origin: target.origin, channels: [] };
function send(method, params = {}, sessionId) {
  const id = ++sequence;
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => { waiting.delete(id); reject(new Error(`CDP timeout: ${method}`)); }, 15000);
    waiting.set(id, { resolve, reject, timer });
    socket.send(JSON.stringify({ id, method, params, ...(sessionId ? { sessionId } : {}) }));
  });
}
async function evaluate(expression) {
  const result = await send('Runtime.evaluate', { expression, returnByValue: true, awaitPromise: true }, session);
  if (result.exceptionDetails) throw new Error('O JavaScript do teste falhou no navegador.');
  return result.result.value;
}
const videoState = `(() => {
  const v=document.getElementById('player');const q=v.getVideoPlaybackQuality();
  return {time:v.currentTime,width:v.videoWidth,height:v.videoHeight,paused:v.paused,
    readyState:v.readyState,frames:q.totalVideoFrames,dropped:q.droppedVideoFrames,
    error:v.error&&v.error.code,message:document.getElementById('message').textContent,
    compatibility:document.getElementById('compatibility')?.textContent||'',
    audioDecodedBytes:v.webkitAudioDecodedByteCount||0,
    mode:typeof compatible!=='undefined'&&compatible?'webm':'hls',
    hlsErrors:window.__vpTestHlsErrors||[]};
})()`;

try {
  const portFile = await until(async () => {
    if (launchError) throw new Error('Não foi possível iniciar o Chrome configurado.');
    try { return await fs.readFile(path.join(profile, 'DevToolsActivePort'), 'utf8'); } catch { return false; }
  }, 15000);
  const [port, endpoint] = portFile.trim().split(/\r?\n/);
  socket = new WebSocket(`ws://127.0.0.1:${port}${endpoint}`);
  await new Promise((resolve, reject) => { socket.onopen = resolve; socket.onerror = reject; });
  socket.onmessage = event => {
    const message = JSON.parse(event.data);
    if (message.id) {
      const callback = waiting.get(message.id);
      if (callback) {
        clearTimeout(callback.timer); waiting.delete(message.id);
        if (message.error) callback.reject(new Error(`CDP error: ${message.error.code}`));
        else callback.resolve(message.result);
      }
    } else if (message.method === 'Network.requestWillBeSent') {
      if (message.params.request.url.startsWith('http:')) insecureRequests++;
    } else if (message.method === 'Network.responseReceived') {
      const response = message.params.response;
      const url = new URL(response.url);
      if (url.pathname.startsWith('/api/media/') || (url.pathname.startsWith('/api/compatible/') && url.pathname.endsWith('/live.webm')))
        network.push({ status: response.status });
    }
  };
  report.browserVersion = (await send('Browser.getVersion')).product;
  const page = await send('Target.createTarget', { url: 'about:blank' });
  session = (await send('Target.attachToTarget', { targetId: page.targetId, flatten: true })).sessionId;
  await send('Page.enable', {}, session);
  await send('Network.enable', {}, session);
  await send('Page.navigate', { url: base }, session);
  await until(() => evaluate('Boolean(document.querySelector("input[name=username]"))'));
  await evaluate(`(() => {
    document.querySelector('input[name=username]').value=${JSON.stringify(login.user)};
    document.querySelector('input[name=password]').value=${JSON.stringify(login.password)};
    document.querySelector('form').requestSubmit();
  })()`);
  await until(() => evaluate('Boolean(document.querySelector("#channels .choose"))'));
  report.pageOrigin = await evaluate('location.origin');
  report.secureContext = await evaluate('window.isSecureContext');
  report.capabilities = await evaluate(`(() => {
    const mse=window.MediaSource||window.ManagedMediaSource;
    return {userAgent:navigator.userAgent,
      h264:Boolean(mse&&mse.isTypeSupported('video/mp4; codecs="avc1.42E01E"')),
      aac:Boolean(mse&&mse.isTypeSupported('audio/mp4; codecs="mp4a.40.2"')),
      webm:document.createElement('video').canPlayType('video/webm; codecs="vp8,opus"')};
  })()`);
  if (target.protocol === 'https:' && (report.pageOrigin !== target.origin || !report.secureContext))
    throw new Error('A página não permaneceu na origem HTTPS esperada.');
  const names = await evaluate('Array.from(document.querySelectorAll("#channels .choose"), b=>b.textContent)');
  const requested = process.env.VP_TEST_CHANNELS?.split(',');
  const candidates = (requested || ['RTP 1 FHD', 'RTP 2 FHD', 'RTP 2 HD', 'RTP 1 HD'])
    .map(name => names.find(actual => actual.replace(/\s+/g,' ').trim() === name)).filter(Boolean)
    .slice(0, requested ? requested.length : 2);
  if (candidates.length < (requested ? requested.length : 2)) throw new Error('Não foram encontrados os canais de teste no catálogo.');
  await evaluate(`(async () => {
    window.__vpTestHlsErrors=[];
    if(typeof useCompatiblePlayback==='function'&&useCompatiblePlayback())return;
    await loadHls();
    const trigger=Hls.prototype.trigger;
    Hls.prototype.trigger=function(event,data){
      if(event===Hls.Events.ERROR)window.__vpTestHlsErrors.push({type:data.type,details:data.details,fatal:data.fatal,
        status:data.response&&data.response.code||0});
      return trigger.call(this,event,data);
    };
  })()`);
  for (const name of candidates) {
    console.log(`A testar ${name}…`);
    await evaluate(`(() => {
      const search=document.getElementById('search');search.value=${JSON.stringify(name)};
      search.dispatchEvent(new Event('input',{bubbles:true}));
      Array.from(document.querySelectorAll('#channels .choose')).find(b=>b.textContent===${JSON.stringify(name)}).click();
      document.getElementById('player').muted=true;document.getElementById('start').click();
    })()`);
    const first = await until(async () => {
      const state = await evaluate(videoState);
      if (state.error) throw new Error(`O navegador devolveu erro de vídeo ${state.error}.`);
      if (!state.width && state.message.includes('codecs')) throw new Error('O navegador não suporta os codecs deste canal.');
      return state.width > 0 && state.height > 0 && state.frames > 0 && !state.paused ? state : false;
    });
    await delay(observationMs);
    const last = await evaluate(videoState);
    const channel = { name, width: last.width, height: last.height, frames: last.frames,
      framesAdvanced: last.frames - first.frames, secondsAdvanced: Math.round((last.time - first.time) * 100) / 100,
      droppedFrames: last.dropped, playing: !last.paused && !last.error,
      mode:last.mode,audioDecodedBytes:last.audioDecodedBytes };
    if (!channel.playing || channel.framesAdvanced < 10 || channel.secondsAdvanced < 1)
      throw new Error('O vídeo não avançou durante a janela de observação.');
    report.channels.push(channel);
    console.log(JSON.stringify(channel));
    const screenshot = await send('Page.captureScreenshot', { format: 'png' }, session);
    await fs.writeFile(path.join(outputDirectory, `${outputPrefix}-${report.channels.length}.png`), Buffer.from(screenshot.data, 'base64'));
  }
  await evaluate('document.getElementById("stop").click()');
  report.mediaResponses = network.length;
  report.mediaHttpErrors = network.filter(response => response.status >= 400).length;
  report.insecureRequests = insecureRequests;
  report.passed = report.mediaHttpErrors === 0 && (target.protocol !== 'https:' || insecureRequests === 0);
  if (!report.passed) throw new Error('Foram observados erros HTTP nos recursos de vídeo.');
  await fs.writeFile(path.join(outputDirectory, `${outputPrefix}.json`), JSON.stringify(report, null, 2) + '\n');
  console.log(JSON.stringify({ passed: true, channels: report.channels.length,
    mediaResponses: report.mediaResponses, mediaHttpErrors: report.mediaHttpErrors, insecureRequests }));
} catch (error) {
  report.passed = false;
  report.error = error.message;
  try { report.playback = await evaluate(videoState); } catch { /* The page may not have loaded yet. */ }
  report.mediaResponses = network.length;
  report.mediaHttpErrors = network.filter(response => response.status >= 400).length;
  await fs.writeFile(path.join(outputDirectory, `${outputPrefix}.json`), JSON.stringify(report, null, 2) + '\n');
  console.error(error.message);
  console.error(JSON.stringify({capabilities:report.capabilities,playback:report.playback,
    mediaResponses:report.mediaResponses,mediaHttpErrors:report.mediaHttpErrors}));
  process.exitCode = 1;
} finally {
  if (socket?.readyState === WebSocket.OPEN) {
    try { await send('Browser.close'); } catch { /* The browser may close before acknowledging. */ }
    socket.close();
  }
  for (let count = 0; count < 30 && !exited; count++) await delay(100);
  if (!exited && chrome.pid) spawnSync('taskkill', ['/PID', String(chrome.pid), '/T', '/F'], { windowsHide: true, stdio: 'ignore' });
  // Only remove the fresh task-specific directory created above, under the resolved OS temp root.
  const resolvedProfile = path.resolve(profile);
  if (path.dirname(resolvedProfile) === tempRoot && path.basename(resolvedProfile).startsWith('vp-stream-tv-browser-'))
    await fs.rm(resolvedProfile, { recursive: true, force: true, maxRetries: 5, retryDelay: 200 });
}
