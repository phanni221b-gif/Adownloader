'use strict';
// Page-context segment fetch: the background authorizes a segment only while the tab still shows
// the page the playlist came from, and the content script fetches it with the page's own fetch.
const fs=require('fs'),vm=require('vm'),assert=require('assert/strict');
const callbacks={};const event=n=>({addListener(fn){(callbacks[n]??=[]).push(fn);}});
const browser={webRequest:{onBeforeSendHeaders:event('before'),onHeadersReceived:event('response'),onBeforeRedirect:event('redirect'),onCompleted:event('complete'),onErrorOccurred:event('error'),filterResponseData(){return {write(){},disconnect(){},close(){}};}},runtime:{onMessage:event('message'),sendNativeMessage(){return Promise.resolve();}},tabs:{onRemoved:event('removed')}};
const ctx=vm.createContext({browser,URL,Date,Map,Set,performance,TextDecoder,Uint8Array,ArrayBuffer,setTimeout,clearTimeout});
for(const name of ['request_context','background'])vm.runInContext(fs.readFileSync('app/src/main/assets/media_sniffer/'+name+'.js','utf8'),ctx);
const send=(m,s)=>{for(const fn of callbacks.message){const r=fn(m,s);if(r!==undefined)return r;}};
const page='https://page.test/watch?id=1',top={tab:{id:4,url:page},frameId:0},frame={tab:{id:4,url:page},frameId:3};
send({kind:'page-meta',pageUrl:page,pageTitle:'t'},top);
(async()=>{
  const id='0123456789abcdef0123';
  assert.equal((await send({kind:'authorize-segment',id,url:'https://cdn.test/s/1.ts',page},frame)).ok,true);
  assert.equal((await send({kind:'authorize-segment',id,url:'https://cdn.test/s/2.ts',page:'https://page.test/other'},frame)).ok,false,'another page is refused');
  assert.equal((await send({kind:'authorize-segment',id,url:'file:///etc/passwd',page},frame)).ok,false,'non-http is refused');
  assert.equal((await send({kind:'authorize-segment',id:'bad',url:'https://cdn.test/s/3.ts',page},frame)).ok,false,'malformed id is refused');
  // The page fetch is tracked like a manifest bootstrap: its request becomes a bootstrap request.
  const before=callbacks.before.map(fn=>fn({requestId:'r1',url:'https://cdn.test/s/1.ts',tabId:4,frameId:3,type:'xmlhttprequest',requestHeaders:[{name:'Origin',value:'https://page.test'}]}));
  assert.ok(before.some(r=>r&&r.requestHeaders),'the segment request is matched to its authorization');
  assert.equal(vm.runInContext('bootstrapRequests.size',ctx),1);
  // The content script handles fetch-segment with a larger bound than a manifest.
  const transport=fs.readFileSync('app/src/main/assets/media_sniffer/manifest_transport.js','utf8');
  assert.ok(transport.includes("m.kind==='fetch-segment'")&&transport.includes("authorize-segment"));
  console.log('Page-context segment fetch authorization: PASS');
})().catch(e=>{console.error(e);process.exit(1);});
