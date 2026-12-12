'use strict';
const assert=require('assert/strict'),fs=require('fs'),vm=require('vm');
function fixture(top=true,extra={}){
 const sent=[],selectors=new Map(),listeners={},intervals=[],state={fullQueries:0,children:[]};let mutation,resources;
 const element=(tag,src='')=>({nodeType:1,tagName:tag.toUpperCase(),src,currentSrc:src,currentTime:0,paused:true,_events:{},addEventListener(n,fn){this._events[n]=fn;},fire(n){this._events[n]?.();},matches(q){return q.split(',').includes(tag);},getAttribute(q){return q==='src'?src:null;},querySelectorAll(){return[];}});
 const root={nodeType:1,matches:()=>false,querySelectorAll(){state.fullQueries++;return state.children;}};
 const document={documentElement:root,title:'Document - Example',querySelector:q=>selectors.get(q)||null,addEventListener:(name,fn)=>listeners[name]=fn};
 const location={href:'https://example.test/post',hostname:'example.test',origin:'https://example.test',pathname:'/post',search:''},window={addEventListener:(name,fn)=>listeners[name]=fn};window.top=top?window:{};
 const browser={runtime:{sendMessage(m){sent.push(m);return Promise.resolve({tabId:1});},sendNativeMessage(){return Promise.resolve();}}};
 const context=vm.createContext({document,window,location,browser,URL,WeakMap,WeakSet,Set,Map,Promise,performance:{now:()=>0,getEntriesByType:()=>[]},MutationObserver:class{constructor(fn){mutation=fn;}observe(){}disconnect(){}},PerformanceObserver:class{constructor(fn){resources=fn;}observe(){}disconnect(){}},setInterval:fn=>(intervals.push(fn),intervals.length),clearInterval:()=>{},...extra});
 vm.runInContext(fs.readFileSync('app/src/main/assets/media_sniffer/content.js','utf8'),context);
 return{context,sent,selectors,state,location,element,mutate:records=>mutation(records),resources:e=>resources({getEntries:()=>e}),intervals,root};
}
const flush=()=>new Promise(resolve=>setImmediate(resolve));
(async()=>{
 const f=fixture();f.selectors.set('meta[property="og:title"]',{content:'OG title'});f.selectors.set('meta[name="twitter:title"]',{content:'Twitter title'});f.selectors.set('main h1',{textContent:'Main heading'});f.selectors.set('h1',{textContent:'Unrelated first heading'});
 const metadata=async()=>{f.mutate([{type:'attributes',attributeName:'content',target:{}}]);await flush();return f.sent.filter(x=>x.kind==='page-meta').at(-1);};
 assert.equal((await metadata()).pageTitle,'OG title');f.selectors.delete('meta[property="og:title"]');assert.equal((await metadata()).pageTitle,'Twitter title');f.selectors.delete('meta[name="twitter:title"]');assert.equal((await metadata()).pageTitle,'Main heading');f.selectors.delete('main h1');assert.equal((await metadata()).pageTitle,'Unrelated first heading');f.selectors.delete('h1');f.selectors.set('meta[property="og:site_name"]',{content:'Example'});assert.equal((await metadata()).pageTitle,'Document');
 for(let n=0;n<300;n++)f.mutate([{type:'childList',addedNodes:[f.element('span')]}]);await flush();assert.equal(f.state.fullQueries,1,'Unrelated mutations must not rescan the whole document');
 f.resources([{name:'https://cdn.test/a.m3u8'}]);f.mutate([{type:'childList',addedNodes:[f.element('span')]}]);await flush();assert.equal(f.sent.filter(x=>x.source==='performance-resource').length,1,'Resource observation must not replay the full buffer');
 const video=f.element('video','blob:https://example.test/private');f.mutate([{type:'childList',addedNodes:[video]}]);assert(f.sent.some(x=>x.signal==='MSE_PLAYBACK_DETECTED'));assert(!f.sent.some(x=>x.kind==='candidate'&&x.url.startsWith('blob:')));assert(!f.sent.some(x=>x.signal==='PLAYBACK_PROGRESS'));video.currentTime=1;video.paused=false;video.fire('timeupdate');video.fire('timeupdate');assert.equal(f.sent.filter(x=>x.signal==='PLAYBACK_PROGRESS').length,1,'Playback evidence requires actual time progress and is emitted once per source');
 f.state.children=[f.element('video','https://cdn.test/real.mp4')];f.location.href='https://example.test/new-post';f.selectors.set('meta[property="og:title"]',{content:'Late new post'});await metadata();assert(f.sent.some(x=>x.kind==='candidate'&&x.pageUrl.endsWith('/new-post')&&x.pageTitle==='Late new post'));assert.equal(f.state.fullQueries,2,'One document rescan is allowed for a new SPA page');
 const sub=fixture(false);sub.selectors.set('meta[property="og:title"]',{content:'Frame advertisement title'});sub.mutate([{type:'childList',addedNodes:[sub.element('video','https://cdn.test/frame.mp4')]}]);await flush();assert(!sub.sent.some(x=>x.kind==='page-meta'));assert.equal(sub.sent.find(x=>x.kind==='candidate').pageTitle,'');
 {const r=fixture();const live=r.element('video','https://cdn.test/live.m3u8'),idle=r.element('video','https://cdn.test/idle.mp4');live.currentTime=5;live.paused=false;r.state.children=[live,idle];r.mutate([{type:'childList',addedNodes:[live,idle]}]);await flush();
 assert.equal(typeof r.context.adownloaderRescan,'function','the app can ask this frame to report again');
 const count=(kind,pred=()=>true)=>r.sent.filter(x=>x.kind===kind&&pred(x)).length;
 const c0=count('candidate'),p0=count('stream-signal',x=>x.signal==='PLAYBACK_PROGRESS');
 assert.equal(r.context.adownloaderRescan(),1,'one element is playing');await flush();
 assert.equal(count('candidate')-c0,2,'each address is reported once per rescan, never twice');
 assert.equal(count('stream-signal',x=>x.signal==='PLAYBACK_PROGRESS'&&x.playingUrl==='https://cdn.test/live.m3u8')-p0,1,'the playing element reports the address it plays');
 assert(!r.sent.some(x=>x.signal==='PLAYBACK_PROGRESS'&&x.playingUrl==='https://cdn.test/idle.mp4'),'a paused element is not reported as playing');
 assert.equal(live.paused,false,'the rescan does not touch playback');
 r.context.adownloaderRescan();await flush();assert.equal(count('candidate')-c0,4,'a second rescan again sends each address once');
 live.paused=true;const s0=count('stream-signal',x=>x.signal==='RESCAN');assert.equal(r.context.adownloaderRescan(),0);await flush();assert.equal(count('stream-signal',x=>x.signal==='RESCAN')-s0,1,'with nothing playing the page summary is still refreshed');}
 {const g=fixture();const meta=async()=>{g.mutate([{type:'attributes',attributeName:'content',target:{}}]);await flush();return g.sent.filter(x=>x.kind==='page-meta').at(-1);};
  g.selectors.set('meta[property="og:title"]',{content:'사이트 공통 제목'});g.selectors.set('h1',{textContent:' 실제  게시물 제목 '});const m=await meta();assert.equal(m.pageTitle,'사이트 공통 제목');assert.equal(JSON.stringify(m.pageTitles),JSON.stringify(['사이트 공통 제목','실제 게시물 제목','Document']),'every title candidate goes to the app, which skips site-wide ones');}
 {const g=fixture();g.context.document.querySelectorAll=q=>q.includes('detail-meta')?[{textContent:'\n  입대예정vs전역예정 시리즈  ',closest:()=>null}]:[];g.mutate([{type:'attributes',attributeName:'content',target:{}}]);await flush();const m=g.sent.filter(x=>x.kind==='page-meta').at(-1);assert.equal(m.pageTitle,'입대예정vs전역예정 시리즈','a post title shown in the detail block comes before the site-wide document title');}
 console.log('Content metadata priority, late title, incremental DOM/resources, SPA and iframe isolation, app rescan: PASS');
})().catch(error=>{console.error(error);process.exitCode=1;});
