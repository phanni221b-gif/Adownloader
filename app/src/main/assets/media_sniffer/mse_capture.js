'use strict';
// Play-while-saving. Wraps MediaSource.addSourceBuffer and SourceBuffer.appendBuffer in the page
// so that, only while the user runs a capture from the app, a copy of every buffer the page's own
// player appends is sent to the app, which rebuilds the file from them. Nothing is fetched: these
// are the bytes the player already received and is about to play. Init segments (ftyp/moov, a few
// KB) are remembered from the start so a capture started mid-play can still be decoded.
// Encrypted (EME) media is not captured: the app stops when the page uses MediaKeys.
(()=>{
 const page=window.wrappedJSObject;
 if(!page||typeof exportFunction!=='function'||!page.MediaSource||!page.SourceBuffer)return;
 const MS=page.MediaSource.prototype,SB=page.SourceBuffer.prototype;
 const addSB=MS.addSourceBuffer,append=SB.appendBuffer;
 if(typeof addSB!=='function'||typeof append!=='function')return;
 const info=new WeakMap(),known=[];let nextId=1,sink=null,seq=0,encrypted=false;
 // Media the player appended before a capture started (it will not append it again): the most
 // recent EARLY_LIMIT bytes, about what a player keeps buffered ahead, handed over on start.
 const early=[];let earlyBytes=0;const EARLY_LIMIT=41943040;
 const INIT_LIMIT=4194304,PART=49152;
 const meta=sb=>{let m=info.get(sb);if(!m){m={id:nextId++,mime:'',init:null};info.set(sb,m);if(known.length<16)known.push(m);}return m;};
 const type=(b,o)=>String.fromCharCode(b[o+4],b[o+5],b[o+6],b[o+7]);
 const isInit=b=>{if(b.length<8)return false;const t=type(b,0);return t==='ftyp'||t==='moov';};
 function copy(data){
  // Fast path: a view in this scope over the page's buffer (the content script's principal
  // subsumes the page's), then one native copy. Slow path: element-wise through the wrapper.
  try{const ab=ArrayBuffer.isView(data)?data.buffer:data,off=ArrayBuffer.isView(data)?data.byteOffset:0,len=ArrayBuffer.isView(data)?data.byteLength:data.byteLength;return new Uint8Array(ab,off,len).slice();}catch(_){}
  let view;
  if(page.ArrayBuffer.isView(data))view=new page.Uint8Array(data.buffer,data.byteOffset,data.byteLength);
  else view=new page.Uint8Array(data);
  const out=new Uint8Array(view.length);
  try{out.set(view);}catch(_){for(let i=0;i<view.length;i++)out[i]=view[i];}
  return out;
 }
 function b64(bytes){let s='';for(let i=0;i<bytes.length;i+=32768)s+=String.fromCharCode.apply(null,bytes.subarray(i,i+32768));return btoa(s);}
 function position(){let pos=-1,dur=-1;try{for(const v of document.querySelectorAll('video,audio')){if(v.currentTime>pos){pos=v.currentTime;dur=v.duration;}}}catch(_){}return{pos:Number.isFinite(pos)?pos:-1,dur:Number.isFinite(dur)?dur:-1};}
 function emit(m,bytes,init){
  if(!sink)return;
  const n=++seq,parts=Math.max(1,Math.ceil(bytes.length/PART)),p=position();
  for(let i=0;i<parts;i++)sink({kind:'mse-data',sb:m.id,mime:m.mime,init,seq:n,part:i,parts,size:bytes.length,pos:p.pos,dur:p.dur,data:b64(bytes.subarray(i*PART,(i+1)*PART))});
 }
 // Why a capture stopped growing: counted only while a capture runs and read by the app with
 // mse-state when the data stops. Element and buffer state, event counts and a short event log;
 // no URLs, no data.
 const diag={since:0,events:{},log:[],sbEvents:{},msEvents:{},gapJumps:0,reseeks:0,lastAppend:0,plays:0,playErrors:{}};
 const DIAG_EVENTS=['waiting','stalled','error','emptied','abort','ended','suspend','pause','playing'],LOGGED=['waiting','stalled','error','emptied','abort','ended'];
 const sources=[],seenMs=new WeakSet(),listened=new WeakSet();
 const count=(o,k)=>{o[k]=(o[k]||0)+1;};
 // Listened on each element itself (events of an element in a shadow tree reach the document
 // retargeted to its host, so a document listener cannot tell them apart).
 function listen(v){try{if(listened.has(v))return;listened.add(v);for(const t of DIAG_EVENTS)v.addEventListener(t,onMedia);}catch(_){}}
 // play() the driver asks for; a refusal (NotAllowedError, AbortError...) is counted by name.
 function play(v){diag.plays++;try{const p=v.play();if(p&&typeof p.then==='function')p.then(()=>{},e=>{if(sink)count(diag.playErrors,String(e&&e.name||'Error').slice(0,40));});}catch(e){count(diag.playErrors,String(e&&e.name||'Error').slice(0,40));}}
 function onMedia(e){if(!sink)return;const el=e.currentTarget||e.target;if(!el)return;count(diag.events,e.type);if(LOGGED.includes(e.type)){diag.log.push({e:e.type,ms:Date.now()-diag.since,pos:Math.round((el.currentTime||0)*10)/10});if(diag.log.length>16)diag.log.shift();}}
 function watch(ms,sb){
  try{if(ms&&!seenMs.has(ms)&&sources.length<8){seenMs.add(ms);sources.push(ms);for(const t of ['sourceended','sourceclose'])ms.addEventListener(t,()=>{if(sink)count(diag.msEvents,t);});}}catch(_){}
  try{for(const t of ['error','abort'])sb.addEventListener(t,()=>{if(sink)count(diag.sbEvents,t);});}catch(_){}
 }
 const clean=s=>String(s||'').replace(/[a-z][a-z0-9+.-]*:\/\/\S+/gi,'<url>').replace(/[?#]\S*/g,'').slice(0,120);
 const r1=v=>Number.isFinite(v)?Math.round(v*10)/10:-1;
 function state(){
  const now=Date.now(),out={visibility:String(document.visibilityState||''),online:navigator.onLine!==false,capturing:!!sink,sinceMs:diag.since?now-diag.since:-1,lastAppendAgoMs:diag.lastAppend?now-diag.lastAppend:-1,events:Object.assign({},diag.events),log:diag.log.slice(),sbEvents:Object.assign({},diag.sbEvents),msEvents:Object.assign({},diag.msEvents),gapJumps:diag.gapJumps,reseeks:diag.reseeks,plays:diag.plays,playErrors:Object.assign({},diag.playErrors),mediaSources:[],player:null};
  try{for(const ms of sources)out.mediaSources.push(String(ms.readyState));}catch(_){}
  let best=null;try{for(const v of document.querySelectorAll('video,audio'))if(!best||(v.duration||0)>(best.duration||0))best=v;}catch(_){}
  if(best){let ahead=0,ranges=0;try{const b=best.buffered,t=best.currentTime;ranges=b.length;for(let i=0;i<b.length;i++)if(b.end(i)>t&&b.start(i)<=t+0.3)ahead=b.end(i)-t;}catch(_){}
   out.player={readyState:best.readyState|0,networkState:best.networkState|0,paused:!!best.paused,seeking:!!best.seeking,ended:!!best.ended,currentTime:r1(best.currentTime),duration:r1(best.duration),bufferedAhead:r1(ahead),bufferedRanges:ranges,errorCode:best.error?best.error.code|0:0,errorMessage:best.error?clean(best.error.message):''};}
  return out;
 }
 function grab(sb,data){
  const m=meta(sb),bytes=copy(data),init=isInit(bytes)||(!m.init&&m.mime.indexOf('mp2t')<0&&bytes.length<=INIT_LIMIT&&m.seen===undefined);
  m.seen=true;
  if(init&&bytes.length<=INIT_LIMIT)m.init=bytes;
  if(!sink){
   if(!init){early.push({m,bytes});earlyBytes+=bytes.length;while(earlyBytes>EARLY_LIMIT&&early.length){earlyBytes-=early.shift().bytes.length;}}
   return;
  }
  diag.lastAppend=Date.now();
  emit(m,bytes,init);
 }
 exportFunction(function(mime){const sb=addSB.call(this,mime);try{meta(sb).mime=String(mime).slice(0,120);}catch(_){}watch(this,sb);return sb;},MS,{defineAs:'addSourceBuffer'});
 exportFunction(function(data){try{grab(this,data);}catch(_){}return append.call(this,data);},SB,{defineAs:'appendBuffer'});
 try{document.addEventListener('encrypted',()=>{encrypted=true;if(sink)sink({kind:'mse-encrypted'});},true);}catch(_){}
 function ended(){if(sink)sink({kind:'mse-ended'});}
 // Fast mode: the real player is kept loading by moving playback to the end of what it has
 // already buffered, so it fetches the next fragments back to back at network speed instead of
 // playback speed. Requests are the player's own; only its position is moved.
 // A capture that goes on after its page was reopened first moves playback to where it stopped
 // (seek, once the player knows the length). A small hole between buffered ranges is jumped, and
 // a position that has not moved for STUCK_MS is set again so the player requests it once more.
 let driver=null,seekTo=-1;const muted=new WeakMap(),stuck=new WeakMap();const STUCK_MS=25000;
 function drive(){
  try{for(const v of document.querySelectorAll('video')){
   listen(v);
   if(v.ended||!(v.duration>0))continue;
   const t=v.currentTime,d=v.duration,b=v.buffered;let end=-1,next=-1;
   if(seekTo>0){v.currentTime=Math.min(d-1,seekTo);seekTo=-1;if(v.paused)play(v);continue;}
   const now=Date.now(),st=stuck.get(v);
   if(!st||Math.abs(st.t-t)>0.05)stuck.set(v,{t,at:now});
   else if(now-st.at>=STUCK_MS&&t<d-0.6){st.at=now;diag.reseeks++;try{v.currentTime=t+0.05;}catch(_){}if(v.paused)play(v);continue;}
   for(let i=0;i<b.length;i++){if(b.start(i)<=t+0.3&&b.end(i)>t){end=b.end(i);break;}if(b.start(i)>t&&next<0)next=b.start(i);}
   if(end<0){if(next>0&&next-t<=3){v.currentTime=next+0.05;diag.gapJumps++;}if(v.paused)play(v);continue;}
   if(end>=d-0.25&&t>=d-0.6){ended();continue;}
   if(end-t>1.2)v.currentTime=Math.min(d-0.1,end-0.4);
   if(v.paused)play(v);
  }}catch(_){}
 }
 globalThis.adownloaderMse={
  start(send,options){
   sink=send;seq=0;
   diag.since=Date.now();diag.events={};diag.log=[];diag.sbEvents={};diag.msEvents={};diag.gapJumps=0;diag.reseeks=0;diag.lastAppend=0;diag.plays=0;diag.playErrors={};
   const seek=Number(options&&options.seek);seekTo=seek>0&&Number.isFinite(seek)?seek:-1;
   if(encrypted)send({kind:'mse-encrypted'});
   for(const m of known)if(m.init)emit(m,m.init,true);
   for(const e of early.splice(0))emit(e.m,e.bytes,false);
   earlyBytes=0;
   try{for(const v of document.querySelectorAll('video,audio')){
    listen(v);v.removeEventListener('ended',ended);v.addEventListener('ended',ended);
    const rate=Number(options&&options.rate);if(rate>1&&rate<=4)v.playbackRate=rate;
    if(seekTo>0&&v.duration>0){v.currentTime=Math.min(v.duration-1,seekTo);}
    else if(options&&options.restart&&v.duration>0){v.currentTime=0;}
    if(options&&options.play&&v.paused){try{v.play();}catch(_){}}
    if(options&&options.fast){if(!muted.has(v))muted.set(v,v.muted);v.muted=true;}
   }}catch(_){}
   try{if(seekTo>0&&[...document.querySelectorAll('video')].some(v=>v.duration>0))seekTo=-1;}catch(_){}
   if(driver)clearInterval(driver);driver=options&&options.fast?setInterval(drive,250):null;
   return known.length;
  },
  state,
  stop(){sink=null;seekTo=-1;if(driver)clearInterval(driver);driver=null;try{for(const v of document.querySelectorAll('video,audio')){v.removeEventListener('ended',ended);if(v.playbackRate!==1)v.playbackRate=1;if(muted.has(v)){v.muted=muted.get(v);muted.delete(v);}}}catch(_){}}
 };
})();
