'use strict';
// Play-while-saving hook: appends pass through unchanged, are copied only while a capture runs,
// and an init segment appended before the capture is replayed when it starts.
const fs=require('fs'),vm=require('vm'),assert=require('assert/strict');
const appended=[],timer={fn:null};
class SourceBuffer{appendBuffer(d){appended.push(d);}}
class MediaSource{addSourceBuffer(){return new SourceBuffer();}}
const video={currentTime:12,duration:100,paused:true,playbackRate:1,listeners:{},addEventListener(t,f){this.listeners[t]=f;},removeEventListener(t){delete this.listeners[t];},play(){this.paused=false;}};
const page={MediaSource,SourceBuffer,ArrayBuffer,Uint8Array};
const ctx=vm.createContext({window:{wrappedJSObject:page},document:{querySelectorAll:()=>[video],addEventListener(){}},exportFunction(fn,target,o){target[o.defineAs]=fn;return fn;},setInterval:(f)=>{timer.fn=f;return 1;},clearInterval:()=>{timer.fn=null;},ArrayBuffer,Uint8Array,String,Number,Math,btoa:s=>Buffer.from(s,'binary').toString('base64'),globalThis:null});
ctx.globalThis=ctx;
vm.runInContext(fs.readFileSync('app/src/main/assets/media_sniffer/mse_capture.js','utf8'),ctx);
const box=(t,n)=>{const b=new Uint8Array(8+n);b[3]=8+n;for(let i=0;i<4;i++)b[4+i]=t.charCodeAt(i);return b;};
const ms=new MediaSource(),sb=ms.addSourceBuffer('video/mp4; codecs="avc1"');
const init=box('ftyp',4),frag=box('moof',20);
sb.appendBuffer(init);
sb.appendBuffer(frag);
assert.equal(appended.length,2,'appends still reach the real SourceBuffer');
assert.equal(appended[0],init,'the page buffer itself is passed through');
const sent=[];
const sources=ctx.adownloaderMse.start(m=>sent.push(m),{rate:2,restart:true,play:true});
assert.equal(sources,1);
assert.equal(sent.length,2,'the remembered init and the media appended before start are handed over');
assert.equal(sent[0].kind,'mse-data');assert.equal(sent[0].init,true);assert.equal(sent[0].mime,'video/mp4; codecs="avc1"');
assert.deepEqual([...Buffer.from(sent[0].data,'base64')],[...init]);
assert.equal(sent[1].init,false);assert.deepEqual([...Buffer.from(sent[1].data,'base64')],[...frag],'early media is not lost');
assert.equal(video.playbackRate,2);assert.equal(video.currentTime,0);assert.equal(video.paused,false);
const big=new Uint8Array(120000);big[3]=0;big[4]='m'.charCodeAt(0);
sb.appendBuffer(new DataView(big.buffer,10,100000));
const parts=sent.filter(m=>m.seq===3);
assert.equal(parts.length,3,'a large append is split into parts');
assert.equal(parts.reduce((n,p)=>n+Buffer.from(p.data,'base64').length,0),100000);
assert.equal(parts[0].init,false);
video.listeners.ended();
assert.equal(sent.at(-1).kind,'mse-ended');
ctx.adownloaderMse.stop();
const before=sent.length;sb.appendBuffer(frag);
assert.equal(sent.length,before,'nothing is sent after stop');
assert.equal(video.playbackRate,1);
// Fast mode moves the real player to the end of what it has buffered, muted, until the end.
const ranges=[[0,30]];video.buffered={get length(){return ranges.length;},start:i=>ranges[i][0],end:i=>ranges[i][1]};
video.currentTime=0;video.muted=false;video.paused=true;
const fastSent=[];ctx.adownloaderMse.start(m=>fastSent.push(m),{fast:true,play:true});
assert.equal(video.muted,true);assert.ok(timer.fn,'fast mode starts its driver');
timer.fn();assert.ok(video.currentTime>29&&video.currentTime<30,'jumps near the buffered end');
video.currentTime=29.7;timer.fn();assert.equal(video.currentTime,29.7,'waits while the player loads more');
ranges[0][1]=100;timer.fn();assert.ok(video.currentTime>99,'follows the growing buffer');
video.currentTime=99.6;timer.fn();assert.equal(fastSent.at(-1).kind,'mse-ended','reports the end');
ctx.adownloaderMse.stop();assert.equal(timer.fn,null);assert.equal(video.muted,false,'sound restored');
console.log('Play-while-saving MSE hook (incl. fast mode): PASS');
