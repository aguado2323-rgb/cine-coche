const vm=require('vm'),src=require('fs').readFileSync(process.argv[2]||'app/src/main/assets/mando.html','utf8').split('<script>')[1].split('</script>')[0].replace(/startPolling\(\);\s*$/,'');
(async()=>{for(const tablet of [false,true]){
const nodes={},el=id=>nodes[id]??={firstChild:{},lastChild:{},style:{setProperty(){}},classList:{add(){},toggle(k,b){this[k]=b},remove(){}},setAttribute(){}};
let offline=false,s={queueVersion:'v1',queue:['a','b','c'],lib:1,visible:true,vol:3,volMax:10,errorNo:0},l={videos:s.queue.map(id=>({id,title:'Título '+id,folder:'Viaje',pos:0,dur:120000})),lists:[],lib:1},reads=0;
const ctx=vm.createContext({window:{addEventListener(){}},document:{hidden:true,body:el('body'),getElementById:el,querySelectorAll:()=>[],addEventListener(){}},location:{search:tablet?'?tablet=1&k=test':'?k=test'},URLSearchParams,AbortController,setTimeout:()=>0,clearTimeout(){},fetch:async path=>{
let u=new URL(path,'http://localhost'),q=u.searchParams;
if(q.get("c"))ctx.command=q.toString();
if(u.pathname==='/api/library')reads++;
if(u.pathname==='/api/positions')return {ok:true,json:()=>({progress:1,positions:{a:30000}})};
if(q.get('c')==='q_save'){
 if(offline)throw Error('offline');
 l.lists.push({id:'1',name:q.get('name'),items:[...s.queue]});s.lib=++l.lib;
}
return {ok:true,json:()=>structuredClone(u.pathname==='/api/library'?l:s)}}});
const run=x=>vm.runInContext(x,ctx);
run(src);
await run("get('/api/state').then(apply)");
const assert=require("assert");
assert.equal(el("remoteControls").classList.off,tablet);
assert.equal(el("miniNow").classList.off,true);
for(const playing of [true,false]){
for(const canReturnToVideo of [true,false]){
await run("apply({...S,id:'a',title:'A',pos:30000,dur:120000,playing:"+playing+",canReturnToVideo:"+canReturnToVideo+"})");
assert.equal(el('returnVideo').classList.off,tablet||!canReturnToVideo);
if(!el('returnVideo').classList.off){await el('returnVideo').onclick();assert.equal(ctx.command,'c=show_video&id=a&k=test')}
}}
await run("apply({...S,id:null})");assert(el('returnVideo').classList.off);
run("tab='lib';main()");
assert.equal(el("remoteControls").classList.off,true);
assert.equal(el("miniNow").classList.off,tablet);
await run("apply({...S,progress:1})");
assert(el('g').innerHTML.includes('Seguir viendo'));assert.equal(reads,1);
await run("saveQueue('Viaje')");
assert.equal(ctx.command,'c=q_save&version=v1&name=Viaje&k=test');
assert.deepEqual(l.lists[0].items,['a','b','c']);
offline=true;await run("saveQueue('Otra')");
assert(el('to').firstChild.textContent.includes('Sin confirmación'));
console.log('OK',tablet)
}})()
