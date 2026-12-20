'use strict';
const $=id=>document.getElementById(id);
const player=$('player'); let data={channels:[],categories:[]}, selected=null, hls=null, generation=0;
let prepared=false, recoveryTimer=null, compatible=null;
let favorites=new Set(); try{favorites=new Set(JSON.parse(localStorage.getItem('vp-favorites')||'[]'));}catch(e){}
function message(s){$('message').textContent=s;}
async function api(url){const r=await fetch(url,{credentials:'same-origin',cache:'no-store'});const x=await r.json();if(!r.ok)throw Error(x.error||'Erro na comunicação.');return x;}
function render(){const q=$('search').value.toLocaleLowerCase();const c=$('categories').value;const filtered=data.channels.filter(x=>(!c||x.categoryId===c)&&x.name.toLocaleLowerCase().includes(q)&&(!$('favorites').checked||favorites.has(x.id)));$('count').textContent=filtered.length+' canal(is)';const list=$('channels');list.textContent='';for(const x of filtered){const row=document.createElement('div');row.className='channel';const b=document.createElement('button');b.className='choose'+(selected&&selected.id===x.id?' selected':'');b.textContent=x.name;b.onclick=()=>{stop();selected=x;$('title').textContent=x.name;$('start').disabled=false;message('Canal seleccionado. Prima Reproduzir.');render();};const f=document.createElement('button');f.className='star';f.textContent=favorites.has(x.id)?'★':'☆';f.setAttribute('aria-label','Alternar favorito: '+x.name);f.onclick=()=>{if(favorites.has(x.id))favorites.delete(x.id);else favorites.add(x.id);try{localStorage.setItem('vp-favorites',JSON.stringify([...favorites]));}catch(e){}render();};row.append(b,f);list.append(row);}}
async function load(){stop();selected=null;$('start').disabled=true;$('title').textContent='Escolhe um canal';try{data=await api('/api/catalog');$('mode').textContent=data.demo?'DEMONSTRAÇÃO':'Vitor Pinto 2026/2027';$('categories').textContent='';$('categories').append(new Option('Todas',''));for(const c of data.categories)$('categories').append(new Option(c.name,c.id));render();message('Escolhe um canal na lista.');}catch(e){data={channels:[],categories:[]};render();$('mode').textContent='SEM LIGAÇÃO';message(e.message);}}
function stop(){
  generation++;prepared=false;clearTimeout(recoveryTimer);recoveryTimer=null;
  releaseCompatible(compatible);compatible=null;
  const previous=hls;hls=null;if(previous)previous.destroy();
  player.pause();player.removeAttribute('src');player.load();$('start').disabled=!selected;
}
let scriptPromise;
function loadHls(){if(window.Hls)return Promise.resolve();if(!scriptPromise)scriptPromise=new Promise((resolve,reject)=>{const s=document.createElement('script');s.src='https://cdn.jsdelivr.net/npm/hls.js@1.5.18/dist/hls.min.js';s.onload=resolve;s.onerror=()=>{scriptPromise=null;s.remove();reject(Error('Não foi possível carregar o leitor HLS.'));};document.head.append(s);});return scriptPromise;}
function codecMessage(){
  return 'O navegador não suporta os codecs desta emissão. Verifica se a reprodução compatível está disponível no servidor.';
}
function releaseCompatible(playback){
  if(playback&&playback.stopUrl)fetch(playback.stopUrl,{credentials:'same-origin',cache:'no-store',keepalive:true}).catch(()=>{});
}
function canPlayWebm(){return Boolean(player.canPlayType('video/webm; codecs="vp8,opus"'));}
function missingOriginalCodecs(){
  const source=window.MediaSource||window.ManagedMediaSource;
  if(!source||typeof source.isTypeSupported!=='function')return [];
  return [['H.264','video/mp4; codecs="avc1.42E01E"'],['AAC','audio/mp4; codecs="mp4a.40.2"']]
    .filter(([,type])=>!source.isTypeSupported(type)&&!player.canPlayType(type)).map(([name])=>name);
}
function useCompatiblePlayback(){return canPlayWebm()&&missingOriginalCodecs().length>0;}
function incompatibleCodecs(d){
  if(['manifestIncompatibleCodecsError','bufferIncompatibleCodecsError'].includes(d.details))return true;
  const source=window.MediaSource||window.ManagedMediaSource;
  return d.details==='bufferAddCodecError'&&source&&d.mimeType&&!source.isTypeSupported(d.mimeType);
}
function showCompatibility(){
  const missing=missingOriginalCodecs();
  const warning=$('compatibility');
  if(!warning)return;
  warning.hidden=!missing.length;
  warning.textContent=!missing.length?'':canPlayWebm()
    ? 'Modo compatível: o vídeo será preparado no servidor para este navegador.'
    : 'Este navegador não disponibiliza '+missing.join(' e ')+', nem o formato de reprodução compatível.';
}
function hlsError(d){
  try{const detail=JSON.parse(d.networkDetails&&d.networkDetails.responseText||d.response&&d.response.text||'{}');if(detail.error)return detail.error;}catch(e){}
  if(incompatibleCodecs(d))return codecMessage();
  const status=d.response&&d.response.code;
  if(d.type==='mediaError')return 'O navegador não conseguiu descodificar este canal. Experimenta uma versão HD ou SD.';
  return 'Não foi possível carregar o vídeo'+(status?' (HTTP '+status+')':'')+'. Prime Reproduzir para tentar novamente.';
}
function mediaError(){
  const code=player.error&&player.error.code;
  if(code===4)return codecMessage();
  if(code===3)return 'O navegador não conseguiu descodificar o vídeo. Experimenta outro canal ou navegador.';
  if(code===2)return 'A ligação ao vídeo foi interrompida. Prime Reproduzir para tentar novamente.';
  return 'Não foi possível reproduzir o vídeo. Prime Reproduzir para tentar novamente.';
}
async function playCurrent(token){
  try{await player.play();}
  catch(e){
    if(token!==generation||!prepared||e.name==='AbortError')return;
    message(e.name==='NotAllowedError'
      ? 'O navegador aguarda um clique para iniciar o vídeo. Prime Reproduzir ou o botão do leitor.'
      : e.name==='NotSupportedError'?codecMessage():mediaError());
  }
}
function attachHls(url,token){
  const engine=new Hls({backBufferLength:30});hls=engine;
  let networkRetries=0,mediaRecoveries=0;
  const active=()=>token===generation&&hls===engine;
  function fail(d){
    if(!active())return;
    prepared=false;clearTimeout(recoveryTimer);recoveryTimer=null;hls=null;
    // Let HLS finish dispatching its event before releasing its controllers.
    Promise.resolve().then(()=>engine.destroy());
    message(hlsError(d));$('start').disabled=false;
  }
  engine.on(Hls.Events.ERROR,(_,d)=>{
    if(!active())return;
    if(incompatibleCodecs(d)){fail(d);return;}
    if(!d.fatal)return;
    const status=Number(d.response&&d.response.code||d.networkDetails&&d.networkDetails.status||0);
    const upstream=Number(d.networkDetails&&typeof d.networkDetails.getResponseHeader==='function'
      &&d.networkDetails.getResponseHeader('X-Upstream-Status')||0);
    const transient=code=>[0,408,429,500,502,503,504].includes(code);
    if(d.type==='networkError'&&transient(status)&&transient(upstream)){
      if(recoveryTimer!==null)return;
      if(networkRetries<2){
        const delay=1000*++networkRetries;
        message('A ligação à emissão foi interrompida. A tentar restabelecer…');
        recoveryTimer=setTimeout(()=>{
          recoveryTimer=null;if(!active())return;
          try{engine.loadSource(url);if(active())engine.startLoad();}catch(e){fail(d);}
        },delay);
        return;
      }
    }
    if(d.type==='mediaError'&&mediaRecoveries<1
      &&!['manifestIncompatibleCodecsError','bufferIncompatibleCodecsError'].includes(d.details)){
      mediaRecoveries++;
      message('O vídeo foi interrompido. A tentar recuperar o leitor…');
      try{engine.recoverMediaError();if(active())playCurrent(token);}catch(e){fail(d);}
      return;
    }
    fail(d);
  });
  engine.on(Hls.Events.MANIFEST_PARSED,()=>{if(active())playCurrent(token);});
  prepared=true;
  engine.loadSource(url);if(active())engine.attachMedia(player);
}
async function start(){
  if(!selected)return;
  // Keep the loaded source so a new click can grant playback permission or resume it.
  if(prepared&&!player.error){await playCurrent(generation);return;}
  stop();const token=generation;$('start').disabled=true;message('A ligar à emissão…');
  try{
    const convert=useCompatiblePlayback();
    if(convert)message('A preparar o vídeo para este navegador…');
    const playback=await api((convert?'/api/compatible/play/':'/api/play/')+selected.id);
    if(token!==generation){releaseCompatible(playback);return;}
    const {url}=playback;
    if(playback.mode==='webm')compatible=playback;
    if(/\.m3u8(?:[?#]|$)/i.test(url)){
      try{await loadHls();}catch(e){if(!player.canPlayType('application/vnd.apple.mpegurl'))throw e;}
      if(token!==generation)return;
      if(window.Hls&&Hls.isSupported()){
        attachHls(url,token);
      }else if(player.canPlayType('application/vnd.apple.mpegurl')){
        player.src=url;prepared=true;await playCurrent(token);
      }else throw Error('Este navegador não suporta o leitor HLS.');
    }else{
      player.src=url;prepared=true;await playCurrent(token);
    }
  }catch(e){if(token===generation)message(e.message);}
  finally{if(token===generation)$('start').disabled=false;}
}
player.addEventListener('playing',()=>{if(prepared)message(compatible?'A reproduzir (modo compatível).':'A reproduzir.');});
player.addEventListener('waiting',()=>{if(prepared)message(compatible?'A preparar o vídeo para este navegador…':'A aguardar dados da emissão…');});
async function compatibleFailure(token,playback){
  try{
    const status=await api(playback.statusUrl);
    if(token===generation)message(status.error||'A reprodução compatível foi interrompida. Prime Reproduzir.');
  }catch(e){if(token===generation)message(e.message);}
}
player.addEventListener('error',()=>{
  if(prepared&&!hls){prepared=false;if(compatible)compatibleFailure(generation,compatible);else message(mediaError());}
});
player.addEventListener('ended',()=>{
  if(prepared&&compatible){prepared=false;compatibleFailure(generation,compatible);}
});
if(typeof window.addEventListener==='function')window.addEventListener('pagehide',stop);
$('search').oninput=render;$('categories').onchange=render;$('favorites').onchange=render;$('refresh').onclick=load;$('start').onclick=start;$('stop').onclick=()=>{stop();message('Reprodução parada.');};showCompatibility();load();
