import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import vm from 'node:vm';
import { test } from 'node:test';

const source = await fs.readFile(new URL('../src/main/resources/static/app.js', import.meta.url), 'utf8');
const settle = async () => { for (let i = 0; i < 12; i++) await Promise.resolve(); };

async function fixture({ native = false, codecs, webm = false, compatibilityElement = true } = {}) {
  class Element {
    constructor() { this.children = []; this.textContent = ''; this.value = ''; this.events = new Map(); }
    append(...children) { this.children.push(...children); }
    setAttribute(name, value) { this[name] = value; }
    getAttribute(name) { return this[name] || null; }
    removeAttribute(name) { delete this[name]; }
    addEventListener(name, callback) { this.events.set(name, callback); }
    emit(name) { this.events.get(name)?.(); }
  }
  const elements = new Map();
  const get = id => {
    if (id === 'compatibility' && !compatibilityElement) return null;
    if (!elements.has(id)) elements.set(id, new Element());
    return elements.get(id);
  };
  const player = get('player');
  player.paused = true;
  player.error = null;
  player.playCalls = 0;
  player.pause = () => { player.paused = true; };
  player.load = () => { player.error = null; };
  player.canPlayType = type => type.startsWith('video/webm') ? (webm ? 'probably' : '') : (native ? 'probably' : '');
  player.play = () => {
    player.playCalls++;
    if (player.playResult) return player.playResult();
    player.paused = false;
    player.emit('playing');
    return Promise.resolve();
  };
  const instances = [], requests = [], timers = new Map();
  let nextTimer = 0;
  class Hls {
    static Events = { ERROR: 'error', MANIFEST_PARSED: 'manifest', MEDIA_ATTACHED: 'attached' };
    static isSupported() { return !native; }
    constructor() { this.events = new Map(); this.recoveries = 0; this.loads = []; instances.push(this); }
    on(name, callback) { this.events.set(name, callback); }
    emit(name, data) { this.events.get(name)?.(name, data); }
    loadSource(url) { this.loads.push(url); }
    attachMedia(media) { this.media = media; media.src = 'blob:test'; }
    startLoad() { this.started = true; }
    destroy() { this.destroyed = true; }
    recoverMediaError() { this.recoveries++; player.error = null; }
  }
  const context = vm.createContext({
    document: { getElementById: get, createElement: () => new Element() },
    localStorage: { getItem: () => null, setItem() {} },
    Option: function(text, value) { this.text = text; this.value = value; },
    window: { Hls, MediaSource: codecs === undefined ? undefined : { isTypeSupported: () => codecs } }, Hls,
    setTimeout: (callback, delay) => { const id = ++nextTimer; timers.set(id, { callback, delay }); return id; },
    clearTimeout: id => timers.delete(id),
    fetch: async url => {
      requests.push(url);
      return { ok: true, json: async () => url.startsWith('/api/compatible/play/')
        ? { url: '/api/compatible/test/live.webm', stopUrl: '/api/compatible/test/stop', statusUrl: '/api/compatible/test/status', mode: 'webm' }
        : url === '/api/catalog'
        ? { demo: false, categories: [], channels: [{ id: 1, name: 'Canal de teste', categoryId: '' }] }
        : { url: '/api/media/test/index.m3u8' } };
    }
  });
  vm.runInContext(source, context);
  await settle();
  get('channels').children[0].children[0].onclick();
  await get('start').onclick();
  const engine = instances[0];
  if (engine) engine.emit(Hls.Events.MANIFEST_PARSED);
  await settle();
  return {
    player, engine, instances, requests, timers, get,
    error: async data => { engine.emit(Hls.Events.ERROR, { fatal: true, ...data }); await settle(); },
    retry: async () => {
      const entry = timers.entries().next().value;
      assert.ok(entry, 'A recuperação deve ser agendada.');
      timers.delete(entry[0]);
      await entry[1].callback();
      await settle();
    }
  };
}

test('Reproduzir retoma o mesmo vídeo no clique seguinte a um bloqueio de reprodução', async () => {
  const f = await fixture();
  f.player.paused = true;
  f.player.playResult = () => Promise.reject(Object.assign(new Error(), { name: 'NotAllowedError' }));
  f.engine.emit('manifest');
  await settle();
  f.player.playResult = null;
  await f.get('start').onclick();
  assert.equal(f.player.paused, false);
  assert.equal(f.requests.filter(url => url.startsWith('/api/play/')).length, 1);
  assert.equal(f.instances.length, 1);
  assert.ok(!f.engine.destroyed);
});

test('uma falha transitória recupera a ligação sem criar outra sessão de reprodução', async () => {
  const f = await fixture();
  await f.error({ type: 'networkError', response: { code: 503 } });
  assert.ok(!f.engine.destroyed);
  await f.retry();
  assert.ok(f.engine.started);
  assert.equal(f.engine.loads.at(-1), '/api/media/test/index.m3u8');
  assert.equal(f.requests.filter(url => url.startsWith('/api/play/')).length, 1);
});

test('as tentativas de recuperação de rede têm um limite', async () => {
  const f = await fixture();
  for (let i = 0; i < 2; i++) {
    await f.error({ type: 'networkError', response: { code: 503 } });
    await f.retry();
  }
  await f.error({ type: 'networkError', response: { code: 503 } });
  assert.ok(f.engine.destroyed);
  assert.equal(f.timers.size, 0);
  assert.match(f.get('message').textContent, /Reproduzir/);
});

test('Parar cancela uma recuperação pendente', async () => {
  const f = await fixture();
  await f.error({ type: 'networkError' });
  assert.equal(f.timers.size, 1);
  f.get('stop').onclick();
  assert.equal(f.timers.size, 0);
  assert.ok(f.engine.destroyed);
  assert.equal(f.get('message').textContent, 'Reprodução parada.');
});

test('mudar de canal cancela a recuperação e ignora eventos do leitor anterior', async () => {
  const f = await fixture();
  await f.error({ type: 'networkError' });
  f.get('channels').children[0].children[0].onclick();
  assert.equal(f.timers.size, 0);
  await f.get('start').onclick();
  const current = f.instances.at(-1);
  current.emit('manifest');
  await f.error({ type: 'mediaError' });
  assert.ok(!current.destroyed);
  assert.equal(f.get('message').textContent, 'A reproduzir.');
});

test('uma descodificação falhada é recuperada uma vez e não entra em ciclo', async () => {
  const f = await fixture();
  f.player.error = { code: 3 };
  await f.error({ type: 'mediaError', details: 'bufferAppendError' });
  assert.equal(f.engine.recoveries, 1);
  assert.ok(!f.engine.destroyed);
  f.player.error = { code: 3 };
  await f.error({ type: 'mediaError', details: 'bufferAppendError' });
  assert.ok(f.engine.destroyed);
});

test('codecs incompatíveis não são tratados como uma falha transitória', async () => {
  const f = await fixture();
  await f.error({ type: 'mediaError', details: 'manifestIncompatibleCodecsError' });
  assert.ok(f.engine.destroyed);
  assert.equal(f.engine.recoveries, 0);
  assert.equal(f.timers.size, 0);
  assert.match(f.get('message').textContent, /codecs/);
});

test('uma recusa do fornecedor não gera tentativas automáticas', async () => {
  const f = await fixture();
  await f.error({ type: 'networkError', response: { code: 502, text: '{"error":"O fornecedor recusou o acesso ao vídeo (HTTP 401)."}' },
    networkDetails: { getResponseHeader: name => name === 'X-Upstream-Status' ? '401' : null } });
  assert.ok(f.engine.destroyed);
  assert.equal(f.timers.size, 0);
  assert.match(f.get('message').textContent, /HTTP 401/);
});

test('uma rejeição tardia de play não substitui a mensagem de Parar', async () => {
  const f = await fixture();
  let reject;
  f.player.playResult = () => new Promise((resolve, failure) => { reject = failure; });
  f.engine.emit('manifest');
  f.get('stop').onclick();
  reject(Object.assign(new Error(), { name: 'NotAllowedError' }));
  await settle();
  assert.equal(f.get('message').textContent, 'Reprodução parada.');
});

test('o leitor HLS nativo também retoma sem reiniciar a sessão', async () => {
  const f = await fixture({ native: true });
  f.player.paused = true;
  await f.get('start').onclick();
  assert.equal(f.player.paused, false);
  assert.equal(f.requests.filter(url => url.startsWith('/api/play/')).length, 1);
  assert.equal(f.instances.length, 0);
});

test('uma falha de formato no leitor nativo apresenta o motivo e permite uma nova tentativa', async () => {
  const f = await fixture({ native: true });
  f.player.error = { code: 4 };
  f.player.emit('error');
  assert.match(f.get('message').textContent, /codecs/);
  await f.get('start').onclick();
  assert.equal(f.requests.filter(url => url.startsWith('/api/play/')).length, 2);
  assert.equal(f.player.paused, false);
});

test('um Chromium sem H.264 e AAC mostra um aviso de compatibilidade', async () => {
  const f = await fixture({ codecs: false });
  assert.equal(f.get('compatibility').hidden, false);
  assert.match(f.get('compatibility').textContent, /H\.264 e AAC/);
  assert.match(f.get('compatibility').textContent, /formato de reprodução compatível/);
});

test('uma página anterior em cache continua a carregar mesmo sem a área de compatibilidade', async () => {
  const f = await fixture({ codecs: false, compatibilityElement: false });
  assert.ok(f.engine);
  assert.equal(f.player.paused, false);
});

test('uma falha de codec não fatal termina com o motivo correto, sem recuperação de rede', async () => {
  const f = await fixture({ codecs: false });
  await f.error({ type: 'mediaError', details: 'bufferAddCodecError', fatal: false,
    mimeType: 'video/mp4;codecs=avc1.640028' });
  assert.ok(f.engine.destroyed);
  assert.equal(f.engine.recoveries, 0);
  assert.equal(f.timers.size, 0);
  assert.match(f.get('message').textContent, /codecs.*compatível/);
});

test('um Chromium sem H.264/AAC escolhe a conversão WebM automaticamente', async () => {
  const f = await fixture({ codecs: false, webm: true });
  assert.equal(f.instances.length, 0);
  assert.ok(f.requests.includes('/api/compatible/play/1'));
  assert.ok(!f.requests.includes('/api/play/1'));
  assert.equal(f.player.src, '/api/compatible/test/live.webm');
  assert.match(f.get('message').textContent, /A reproduzir \(modo compatível\)/);
  assert.match(f.get('compatibility').textContent, /Modo compatível/);
});

test('Parar liberta o conversor e Retomar não cria outra conversão', async () => {
  const f = await fixture({ codecs: false, webm: true });
  f.player.paused = true;
  await f.get('start').onclick();
  assert.equal(f.requests.filter(url => url === '/api/compatible/play/1').length, 1);
  f.get('stop').onclick();
  assert.equal(f.requests.filter(url => url === '/api/compatible/test/stop').length, 1);
  assert.equal(f.player.paused, true);
});
