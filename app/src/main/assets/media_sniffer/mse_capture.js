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
 function grab(sb,data){
  const m=meta(sb),bytes=copy(data),init=isInit(bytes)||(!m.init&&m.mime.indexOf('mp2t')<0&&bytes.length<=INIT_LIMIT&&m.seen===undefined);
  m.seen=true;
  if(init&&bytes.length<=INIT_LIMIT)m.init=bytes;
  emit(m,bytes,init);
 }
 exportFunction(function(mime){const sb=addSB.call(this,mime);try{meta(sb).mime=String(mime).slice(0,120);}catch(_){}return sb;},MS,{defineAs:'addSourceBuffer'});
 exportFunction(function(data){try{grab(this,data);}catch(_){}return append.call(this,data);},SB,{defineAs:'appendBuffer'});
 try{document.addEventListener('encrypted',()=>{encrypted=true;if(sink)sink({kind:'mse-encrypted'});},true);}catch(_){}
 function ended(){if(sink)sink({kind:'mse-ended'});}
 globalThis.adownloaderMse={
  start(send,options){
   sink=send;seq=0;
   if(encrypted)send({kind:'mse-encrypted'});
   for(const m of known)if(m.init)emit(m,m.init,true);
   try{for(const v of document.querySelectorAll('video,audio')){
    v.removeEventListener('ended',ended);v.addEventListener('ended',ended);
    const rate=Number(options&&options.rate);if(rate>1&&rate<=4)v.playbackRate=rate;
    if(options&&options.restart&&v.duration>0){v.currentTime=0;}
    if(options&&options.play&&v.paused){try{v.play();}catch(_){}}
   }}catch(_){}
   return known.length;
  },
  stop(){sink=null;try{for(const v of document.querySelectorAll('video,audio')){v.removeEventListener('ended',ended);if(v.playbackRate!==1)v.playbackRate=1;}}catch(_){}}
 };
})();
