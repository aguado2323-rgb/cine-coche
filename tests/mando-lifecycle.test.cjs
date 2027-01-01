/* Run: node --test tests/mando-lifecycle.test.cjs */
const {test}=require('node:test');
const assert=require('node:assert/strict');
const fs=require('node:fs');
const vm=require('node:vm');
const path=require('node:path');
const html=fs.readFileSync(path.join(__dirname,'../app/src/main/assets/mando.html'),'utf8');
const script=html.match(/<script>([\s\S]*?)<\/script>/)[1];
const state=(lib=0)=>({lib,errorNo:0,queue:[],id:'film',title:'Película',playing:true,pos:12000,dur:60000,visible:true,vol:4,volMax:10});
const library=lib=>({lib,videos:[],lists:[]});

function harness({hidden=false,ignoreAbort=false}={}){
 const elements=new Map(),timers=new Map(),requests=[],events={},windowEvents={};let tick=0,clock=0;
 const el=id=>{
  if(!elements.has(id))elements.set(id,{classList:{add(){},remove(){},toggle(){}},style:{setProperty(){}},setAttribute(){},firstChild:{},lastChild:{},value:0,max:1000,innerHTML:'',textContent:''});
  return elements.get(id);
 };
 const document={hidden,body:el('body'),getElementById:el,querySelectorAll:()=>[],addEventListener:(name,fn)=>events[name]=fn};
 const window={addEventListener:(name,fn)=>windowEvents[name]=fn};
 const fetch=(url,{signal,method='GET'}={})=>new Promise((resolve,reject)=>{
  const r={url,method,signal,done:false,resolve(data){this.done=true;resolve({ok:true,json:async()=>data})},reject(){
   this.done=true;reject(new Error('offline'));
  }};
  requests.push(r);
  if(!ignoreAbort){
   const abort=()=>{r.done=true;reject(new DOMException('Aborted','AbortError'))};
   if(signal.aborted)abort();else signal.addEventListener('abort',abort,{once:true});
  }
 });
 const context=vm.createContext({document,window,fetch,AbortController,URLSearchParams,location:{search:'?k=test'},setTimeout:(fn,delay)=>{timers.set(++tick,{fn,at:clock+delay});return tick},clearTimeout:id=>timers.delete(id)});
 vm.runInContext(script,context);
 const flush=()=>new Promise(resolve=>setImmediate(resolve));
 return {
  requests,timers,document,
  stateReads:()=>requests.filter(r=>r.url.startsWith('/api/state')),
  libraryReads:()=>requests.filter(r=>r.url.startsWith('/api/library')),
  commands:()=>requests.filter(r=>r.method==='POST'),
  setHidden(v){document.hidden=v;events.visibilitychange()},
  page(name){windowEvents[name]()},
  async advance(ms){const end=clock+ms;while(true){
   const next=[...timers].filter(([,t])=>t.at<=end).sort((a,b)=>a[1].at-b[1].at)[0];
   if(!next)break;const [id,t]=next;timers.delete(id);clock=t.at;t.fn();await flush();
  }clock=end;await flush()},
  async respond(r,data){r.resolve(data);await flush()},
  getState:()=>vm.runInContext('S',context),
  plan:(videos,minutes,favorites,currentId)=>JSON.parse(vm.runInContext('JSON.stringify(planTrip('+JSON.stringify(videos)+','+minutes+','+favorites+','+JSON.stringify(currentId)+'))',context)),
  element:el,
  command:(c)=>vm.runInContext('cmd('+JSON.stringify(c)+')',context),
  flush,
 };
}
async function initialize(h){
 await h.respond(h.stateReads().at(-1),state());
 await h.respond(h.libraryReads().at(-1),library(0));
}
test('visible polls normally; hidden cancels timer and resumes exactly once',async()=>{
 const h=harness();await initialize(h);
 await h.advance(1000);assert.equal(h.stateReads().length,2);
 await h.respond(h.stateReads()[1],state());h.setHidden(true);
 await h.advance(60000);assert.equal(h.stateReads().length,2);
 assert.equal(h.timers.size,0);
 h.setHidden(false);h.page('pageshow');h.setHidden(false);
 assert.equal(h.stateReads().length,3);
 assert.equal(h.commands().length,0);
 assert.equal(h.getState().playing,true);
});
test('load while hidden performs no network until foreground',async()=>{
 const h=harness({hidden:true});await h.advance(60000);
 assert.equal(h.requests.length,0);
 h.setHidden(false);h.page('pageshow');assert.equal(h.stateReads().length,1);
});
test('hide aborts in-flight state and late result cannot restart polling',async()=>{
 const h=harness({ignoreAbort:true}),r=h.stateReads()[0];
 h.setHidden(true);assert.equal(r.signal.aborted,true);
 await h.respond(r,state());await h.advance(60000);
 assert.equal(h.requests.length,1);
 h.setHidden(false);assert.equal(h.stateReads().length,2);
});
test('hide aborts dependent library request and discards stale state',async()=>{
 const h=harness({ignoreAbort:true});
 await h.respond(h.stateReads()[0],state());
 const l=h.libraryReads()[0];assert.ok(l);
 h.page('pagehide');assert.equal(l.signal.aborted,true);
 h.page('pageshow');assert.equal(h.stateReads().length,2);
 await h.respond(l,library(0));
 assert.equal(h.getState().id,undefined);
 await h.respond(h.stateReads()[1],state(1));
 await h.respond(h.libraryReads()[1],library(1));
 assert.equal(h.getState().playing,true);
 await h.advance(1000);assert.equal(h.stateReads().length,3);
 assert.equal(h.commands().length,0);
});
test('no automatic retry hidden after failed state request',async()=>{
 const h=harness(),r=h.stateReads()[0];r.reject();await h.flush();
 h.setHidden(true);await h.advance(60000);assert.equal(h.requests.length,1);
 h.setHidden(false);assert.equal(h.stateReads().length,2);
});
test('user command completes even if hidden, without restarting automatic polling',async()=>{
 const h=harness();await initialize(h);
 const c=h.command('resume');
 assert.equal(h.commands().length,1);const request=h.commands()[0];
 h.setHidden(true);assert.equal(request.signal.aborted,false);
 await h.respond(request,state());await c;
 await h.advance(60000);
 assert.equal(h.stateReads().length,1);assert.equal(h.commands().length,1);
 h.setHidden(false);assert.equal(h.stateReads().length,2);
});
test('after a film ends, idle polling continues and a later film is reflected',async()=>{
 const h=harness();await initialize(h);
 await h.advance(1000);
 await h.respond(h.stateReads().at(-1),{...state(),id:null,playing:false,visible:false});
 await h.advance(3000);assert.equal(h.stateReads().length,3);
 await h.respond(h.stateReads().at(-1),{...state(),id:'another'});
 assert.equal(h.getState().id,'another');
 assert.equal(h.commands().length,0);
});
test('explicit end stops automatic polling without affecting future manual reconnection',async()=>{
 const h=harness();await initialize(h);
 const c=h.command('end_journey');
 await h.respond(h.commands().at(-1),{...state(),id:null,playing:false,ending:true});await c;
 await h.advance(60000);assert.equal(h.stateReads().length,1);
 assert.equal(h.getState().ending,true);
 h.element('tripSettings').onclick();
 assert.equal(h.stateReads().length,2);
 await h.respond(h.stateReads().at(-1),state());
 assert.equal(h.getState().ending,undefined);
});

test('trip planner fits duration, prefers favorites, excludes current and unknown duration',()=>{
 const h=harness({hidden:true});
 const videos=[
  {id:'current',dur:1800000,favorite:true,recent:0},
  {id:'oversize',dur:1800001,favorite:true},
  {id:'unknown',dur:0,favorite:true},
  {id:'fav1',dur:600000,favorite:true,recent:5},
  {id:'fav2',dur:1200000,favorite:true,recent:-1},
  {id:'regular',dur:1800000,recent:0}
 ];
 const plan=h.plan(videos,30,false,'current');
 assert.deepEqual(new Set(plan.ids),new Set(['fav1','fav2']));
 assert.equal(plan.total,1800000);
 const favorites=h.plan(videos,15,true,'current');
 assert.deepEqual(favorites.ids,['fav1']);
 assert.equal(favorites.total,600000);
 const noFit=h.plan(videos,5,true,'current');
 assert.deepEqual(noFit.ids,[]);
});
test('trip planner cannot reuse the same video or exceed the time budget',()=>{
 const h=harness({hidden:true});
 const videos=Array.from({length:200},(_,i)=>({id:'v'+i,dur:15001,favorite:i%2===0}));
 const plan=h.plan(videos,15,false,'none');
 assert.equal(new Set(plan.ids).size,plan.ids.length);
 assert.ok(plan.total<=900000);
 assert.ok(plan.ids.length<=100);
});
