'use strict';
const $ = id => document.getElementById(id);
const make = (tag, text, cls) => {const n=document.createElement(tag); if(text!=null)n.textContent=text;if(cls)n.className=cls;return n};
let run, stream, entries=[], current, lastState='', lastDraft='', lastTraceKey='';
const names={arrival:'事件到达',nudge_applied:'原任务收到催促',attached:'催促已归入原任务',score_request:'评分请求正文',score_result:'评分返回',score_applied:'基础分生效',focused:'取得焦点',resumed:'恢复任务',dispatch:'派发执行请求',draft_started:'开始生成',challenger:'候选领先',preempt:'抢占',revoked:'撤销草稿',cancel_requested:'取消旧流',committed:'动作已提交',completed:'任务完成',clock_jump:'时间推进',expired:'事件失效',execution_error:'执行失败',score_error:'评分失败',run_started:'运行开始',stale_score:'迟到的旧评分'};
const states={RUNNING:'执行中',ATTACHED:'已归入原任务',READY:'就绪',PAUSED:'已暂停',SCHEDULED:'等待到点',DONE:'已完成',EXPIRED:'已失效',FAILED:'失败'};
const keyKinds=new Set(['arrival','nudge_applied','attached','focused','resumed','preempt','revoked','committed','completed','clock_jump','expired','execution_error','score_error']);
async function api(path,body){const r=await fetch(path,body===undefined?{}:{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(body)});const j=await r.json();if(!r.ok)throw Error(j.error||r.status);return j;}
function notice(error){$('notice').textContent=error?error.message||String(error):''}
function displayTime(t){return new Date(t).toLocaleTimeString('zh-CN',{timeZone:'Asia/Shanghai',hour12:false});}
function record(title,info,right){const n=make('div',null,'record');n.append(make('strong',title),make('span',right,'score'),make('small',info));return n;}
function update(s){
 current=s;$('clock').textContent=displayTime(s.asOf)+' · 上海';if(s.draft!==lastDraft){$('draft').textContent=s.draft||'—';lastDraft=s.draft;}
 $('epoch').textContent='版本 '+s.epoch+(s.cooldownRemainingMs>0?' · 冷却 '+Math.ceil(s.cooldownRemainingMs/1000)+' 秒':'');
 const sig=JSON.stringify([s.seq,s.tasks]);if(sig===lastState)return;lastState=sig;
 const f=s.tasks.find(t=>t.id===s.focus);$('focusTitle').textContent=f?f.summary:'等待可执行事件';
 $('progress').textContent=f?'已提交 '+f.progress.committedSteps+' / '+f.progress.totalSteps+' 步　'+f.progress.remaining:'';
 $('queueCount').textContent=s.tasks.length+' 项';$('actionCount').textContent=s.actions.length+' 项';
 const selected=$('related').value;$('related').replaceChildren(new Option('独立事件',''));
 for(const t of s.tasks)$('related').add(new Option(t.summary,t.id));$('related').value=selected;
 $('queue').replaceChildren(...s.tasks.map(t=>record(t.summary,(states[t.status]||t.status)+' · '+t.id+(t.scores?' · 重要 '+Math.round(t.scores.importance)+' / 紧急 '+Math.round(t.scores.urgency)+(t.scores.nudgeCount?' · 催促 '+t.scores.nudgeCount+' 次，重要度加 '+Number(t.scores.nudgeBonus.toFixed(1)):''):''),t.scores?t.scores.priority.toFixed(1):'待评分')));
 $('actions').replaceChildren(...s.actions.map(a=>record(a.value,(a.kind==='append'?'清单':'消息箱')+' · '+a.eventId,displayTime(a.at))));
 if(!s.actions.length)$('actions').append(make('p','暂无已提交动作','empty'));
}
function timeline(force=false){
 const f=$('filter').value, sig=f+':'+entries.length;if(!force&&lastTraceKey===sig)return;lastTraceKey=sig;
 const list=entries.filter(e=>f==='all'||(f==='score'?e.kind==='score_request':keyKinds.has(e.kind))).slice().reverse();
 const existing=new Map([...$('timeline').children].filter(n=>n.dataset.seq).map(n=>[n.dataset.seq,n]));
 const nodes=list.map(e=>{if(existing.has(String(e.seq)))return existing.get(String(e.seq));const d=make('details',null,'event');d.dataset.seq=String(e.seq);
 const sm=make('summary');sm.append(make('time',displayTime(e.at)),document.createTextNode(names[e.kind]||e.kind),make('span',e.eventId||'','event-id'));d.append(sm);
 const content=make('div'); const fill=()=>{
  if(!d.open||content.childElementCount)return;
  if(e.kind==='score_request'){
    const messages=e.data.body.messages;
    const snap=JSON.parse(messages[1].content);
    const blocks=messages.length>2
     ? [['已提交的主模型现场',snap],['同批候选与关联事实',JSON.parse(messages.at(-1).content).input]]
     : [['用户目标与判断时刻',{asOf:snap.asOf,user:snap.user}],['目标事件',snap.target],['直接关联的原文',snap.linkedMessages],['当前焦点',snap.focus],['整个待办队列',snap.queue]];
    for(const [label,value] of blocks){const part=make('details');part.append(make('summary',label),make('pre',JSON.stringify(value,null,2)));content.append(part);}
    const raw=make('details');raw.append(make('summary','实际发送的完整 JSON'),make('pre',JSON.stringify(e.data.body,null,2)));content.append(raw);
  }else content.append(make('pre',JSON.stringify(e.data,null,2)));
 };d.append(content);d.addEventListener('toggle',fill);return d;});
 $('timeline').replaceChildren(...nodes);if(!nodes.length)$('timeline').append(make('p','暂无匹配记录','empty'));
}
$('filter').onchange=()=>timeline(true);$('scenario').onchange=()=>{$('goalField').hidden=$('scenario').value!=='manual'};
$('start').onclick=async()=>{try{notice();$('start').disabled=true;const j=await api('/api/runs',{mode:$('mode').value,scenario:$('scenario').value,goal:$('goal').value});
 if(stream)stream.close();run=j.id;entries=[];lastState='';lastTraceKey='';lastDraft='';$('draft').textContent='—';update(j.state);timeline(true);
 $('send').disabled=false;$('advance').disabled=false;$('start').textContent='新建运行';$('subtitle').textContent=$('scenario').selectedOptions[0].text+' · '+$('mode').selectedOptions[0].text;
 stream=new EventSource('/api/runs/'+run+'/stream');stream.onmessage=msg=>{const p=JSON.parse(msg.data);entries.push(...p.entries);update(p.state);timeline();};}catch(e){notice(e)}finally{$('start').disabled=false}};
$('advance').onclick=async()=>{try{await api('/api/runs/'+run+'/advance',{millis:60000});notice();}catch(e){notice(e)}};
$('eventForm').onsubmit=async ev=>{ev.preventDefault();try{const text=$('message').value.trim(),type=$('type').value;if(!text)return;if(type==='nudge'&&!$('related').value)throw Error('请选择需要催办的原任务');
 const data={text,type,source:'operator'};if(type==='checklist')data.items=text.split(/\n/).map(s=>s.trim()).filter(Boolean);if($('related').value)data.replyTo=$('related').value;
 if($('critical').checked)data.isCritical=true;
 await api('/api/runs/'+run+'/events',data);$('message').value='';$('critical').checked=false;notice();}catch(e){notice(e)}};
api('/api/cases').then(j=>{
 for(const c of j.cases)$('scenario').add(new Option(c.title,c.id));
 $('scenario').add(new Option('手动投递','manual'));
 const serial=j.profile==='serial';
 if(serial){$('mode').replaceChildren(new Option('串行决策','BOUNDARY'));$('criticalField').hidden=false;}
 $('connection').textContent=(j.provider==='cloud'?'云模型已接入':'本地模拟模型')+(serial?' · 抢占冷却 30 秒':' · 防抖 '+(j.profile==='production'?(j.holdMs/60000)+' 分钟':j.holdMs+' 毫秒'));
}).catch(notice);
