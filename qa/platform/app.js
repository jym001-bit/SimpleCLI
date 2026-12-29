"use strict";
const $ = id => document.getElementById(id);
const esc = value => String(value ?? "—").replace(/[&<>"']/g, c => ({"&":"&amp;","<":"&lt;",">":"&gt;",'"':"&quot;","'":"&#39;"}[c]));
const labels = {passed:"通过",failed:"未通过",failure:"失败",error:"异常",flaky:"Flaky（重跑通过）",queued:"排队",running:"运行中",interrupted:"中断",cancelled:"已取消",invalid:"无效",missing:"缺失",skipped:"跳过"};
let runs=[], selected=null, current=null, chosen=null, view="overview", liveEnabled=false, busy=false;
const pill = s => '<span class="pill '+ (s==="passed"?"pass": ["failed","failure","error","invalid"].includes(s)?"fail": ["queued","running","flaky"].includes(s)?"wait":"")+'">'+esc(labels[s]||s)+'</span>';
async function api(path, data) {
 const r=await fetch(path,data===undefined?{}:{method:"POST",headers:{"Content-Type":"application/json","X-QA-Request":"console"},body:JSON.stringify(data)});
 const result=await r.json(); if(!r.ok)throw Error(result.error||r.status); return result;
}
function showError(e){$("error").hidden=false;$("error").textContent=e.message;}
function card(label,value,foot){return '<div class="card"><div class="label">'+esc(label)+'</div><strong>'+esc(value)+'</strong><small>'+esc(foot)+'</small></div>';}
function bar(label, n, d, red=false){let p=d?Math.max(0,Math.min(100,100*n/d)):0;return '<div class="barrow"><span class="barlabel">'+esc(label)+'</span><div class="track"><div class="fill '+(red?"red":"")+'" data-width="'+p+'"></div></div><strong>'+esc(n+"/"+d)+'</strong></div>';}
function fillBars(){document.querySelectorAll("[data-width]").forEach(el=>el.style.width=el.dataset.width+"%");}
function overview(){
 let off=runs.find(r=>r.kind==="offline"&&r.suite==="all"&&r.metrics.planned);
 let live=runs.find(r=>r.kind==="live"&&r.metrics.planned);
 let review=runs.find(r=>r.kind==="live"&&r.metrics.reviewed!==undefined);
 $("cards").innerHTML=card("最近完整离线回归",off?off.metrics.passed+"/"+off.metrics.planned:"—",off?labels[off.status]:"等待数据")+card("真实模型原判",live?live.metrics.passed+"/"+live.metrics.valid:"—","有效样本分母")+card("人工复核任务达成",review?review.metrics.reviewed+"/"+review.metrics.planned:"—","首次运行复核记录")+card("源码独立功能复验",review?review.metrics.functional+"/"+review.metrics.planned:"—",review?review.metrics.checks+" 次 JUnit 执行":"尚未复验");
 let hist=runs.filter(r=>r.kind==="offline"&&r.suite==="all"&&r.metrics.planned).slice(0,5).reverse();
 $("trend").innerHTML=hist.length?hist.map(r=>bar(r.name.split("·").pop().trim().slice(0,16),r.metrics.passed,r.metrics.planned)).join(""):'<p>尚无完整回归报告</p>';
 $("livechart").innerHTML=review?bar("执行器原判",review.metrics.passed,review.metrics.planned,true)+bar("复核达成",review.metrics.reviewed,review.metrics.planned)+bar("功能复验",review.metrics.functional,review.metrics.planned)+'<p class="barfoot">'+esc(review.metrics.requests)+" 次请求 · "+esc(review.metrics.tools)+" 次工具调用 · "+esc(review.metrics.tokens)+" Token</p>":"暂无已复核批次";
 const filter=$("filter").value;
 $("runrows").innerHTML=runs.filter(r=>!filter||r.kind===filter).map(r=>'<tr data-id="'+esc(r.id)+'" class="'+(r.id===selected?"selected":"")+'"><td><b>'+esc(r.name)+'</b><small>'+esc(r.id)+'</small></td><td>'+esc(r.kind==="offline"?"离线回归":"真实评测")+'</td><td>'+pill(r.status)+'</td><td>'+esc(r.metrics.planned!==undefined?r.metrics.passed+"/"+r.metrics.planned:"—")+'</td><td>'+esc((r.version||r.jar||"").slice(0,8)||"—")+'</td><td>'+esc(r.created.replace("T"," ").slice(0,19))+'</td></tr>').join("")||'<tr><td colspan="6">暂无记录</td></tr>';
 fillBars();
}
function detail(){
 if(!current)return;
 let r=current,m=r.result;
 $("detail").hidden=false;$("logs").hidden=false;$("comparison").hidden=false;
 $("runname").textContent=r.name;$("runmeta").textContent=r.id+" · "+(labels[r.status]||r.status)+" · "+(r.version||r.jar||"版本未知");
 $("detailmetrics").textContent="计划 "+(m.planned??"—")+"　有效 "+(m.valid??"—")+"　通过 "+(m.passed??"—")+"　Flaky "+(m.flaky??0)+"　有效通过率 "+(m.valid?(m.passed/m.valid*100).toFixed(1)+"%":"—")+"　请求 "+(m.requests??"—")+"　Token "+(m.tokens??"—");
 $("download").hidden=r.kind!=="offline"||!!r.source||!["passed","failed"].includes(r.status);$("cancel").hidden=r.status!=="queued";$("baseline").disabled=!m.cases||!["passed","failed"].includes(r.status);
 $("caserows").innerHTML=Object.entries(m.cases||{}).map(([id,c])=>'<tr data-case="'+esc(id)+'"><td title="'+esc(c.task||id)+'">'+esc(c.task||id)+'</td><td>'+pill(c.status)+'</td><td>'+esc(c.reason)+'</td><td>'+esc(c.requests)+' / '+esc(c.tools)+'</td><td>'+esc(c.functional===undefined?"—":c.functional?c.checks+" 项通过":"失败")+'</td><td>'+esc(r.reviews[id]?.category||"待确认")+'</td></tr>').join("")||'<tr><td colspan="6">等待执行结果</td></tr>';
 $("changes").innerHTML=r.baseline?'<b>'+esc(r.baseline.name)+'</b><p>Flaky 数量：基线 '+esc(r.baseline.flaky??0)+' → 当前 '+esc(r.baseline.current_flaky??0)+'</p><p>'+r.baseline.changes.length+' 项状态变化</p>'+r.baseline.changes.map(c=>'<p>'+esc(c.case)+'　'+esc(labels[c.before]||c.before)+' → '+esc(labels[c.after]||c.after)+'</p>').join(""):"还没有基线，请选择已完成批次并设为基线。";
 $("logtext").textContent=r.events.map(e=>e.at+"  "+e.message).join("\n")+(r.log?"\n\n"+r.log:"");
}
const planState={waiting:"等待",paused:"暂停",queued:"已入队",skipped:"重叠跳过"};
function automation(data){
 const active=data.schedules.filter(p=>p.enabled).length;
 const unread=data.alerts.filter(a=>!a.acknowledged_at).length;
 $("schedule-count").textContent=active+" 已启用";
 $("alert-count").textContent=unread+" 未确认";
 $("nav-alerts").textContent=unread?"("+unread+")":"";
 $("schedule-rows").innerHTML=data.schedules.map(p=>'<tr><td><b>'+esc(p.suite)+'</b></td><td>'+esc(p.interval_minutes)+' 分钟</td><td>'+esc(p.enabled?new Date(p.next_due*1000).toLocaleString():"—")+'</td><td>'+esc(planState[p.last_state]||p.last_state)+'</td><td><button class="secondary" data-plan="'+esc(p.id)+'" data-enabled="'+(!p.enabled)+'">'+(p.enabled?"暂停":"启用")+'</button></td></tr>').join("")||'<tr><td colspan="5">暂无定时计划</td></tr>';
 $("alert-rows").innerHTML=data.alerts.map(a=>'<div class="alert-row"><div><b>'+esc(a.name)+'</b> '+pill(a.status)+'<p>'+esc(a.message)+' · '+esc(a.at.replace("T"," ").slice(0,19))+'</p></div><div class="alert-actions"><button class="secondary" data-open="'+esc(a.run_id)+'">查看</button> '+(a.acknowledged_at?'<span class="badge">已确认</span>':'<button class="secondary" data-ack="'+esc(a.run_id)+'">确认</button>')+'</div></div>').join("")||'<p class="barfoot">暂无失败告警</p>';
}
async function automationAction(path,data){try{await api(path,data);automation(await api("/api/automation"));}catch(e){showError(e);}}
$("schedule-form").onsubmit=e=>{e.preventDefault();automationAction("/api/schedules",{suite:$("schedule-suite").value,minutes:Number($("schedule-interval").value),enabled:true});};
$("schedule-rows").onclick=e=>{const b=e.target.closest("[data-plan]");if(b)automationAction("/api/schedules/"+b.dataset.plan+"/toggle",{enabled:b.dataset.enabled==="true"});};
$("alert-rows").onclick=e=>{const ack=e.target.closest("[data-ack]");const open=e.target.closest("[data-open]");if(ack)automationAction("/api/alerts/"+ack.dataset.ack+"/ack",{});if(open){selected=open.dataset.open;chosen=null;$("caseinfo").hidden=true;view="runs";refresh();}};
async function refresh(){
 if(busy)return;busy=true;
 try{let data=await api("/api/runs");runs=data.runs;liveEnabled=data.live_enabled;$("mode").textContent=liveEnabled?"真实运行已启用":"离线执行模式";if(!selected&&runs.length)selected=runs[0].id;overview();automation(await api("/api/automation"));if(selected){current=await api("/api/runs/"+selected);detail();}displayView();}
 catch(e){showError(e);}finally{busy=false;}
}
const names={overview:"质量概览",runs:"执行记录",cases:"用例与归因",compare:"基线对比",automation:"调度与告警"};
function displayView(){$("title").textContent=names[view];$("crumb").textContent=names[view];$("overview").hidden=view!=="overview";$("runs").hidden=!["overview","runs"].includes(view);$("automation").hidden=view!=="automation";$("detail").hidden=!current||!["runs","cases"].includes(view);$("comparison").hidden=!current||view!=="compare";$("logs").hidden=!current||view!=="runs";document.querySelectorAll(".nav-btn").forEach(b=>b.classList.toggle("active",b.dataset.view===view));}
document.querySelectorAll(".nav-btn").forEach(b=>b.onclick=()=>{view=b.dataset.view;displayView();});
$("runrows").onclick=e=>{let tr=e.target.closest("[data-id]");if(!tr)return;selected=tr.dataset.id;chosen=null;$("caseinfo").hidden=true;view="runs";refresh();};
$("caserows").onclick=e=>{let tr=e.target.closest("[data-case]");if(!tr)return;chosen=tr.dataset.case;let c=current.result.cases[chosen], review=current.reviews[chosen];$("caseinfo").hidden=false;$("casetitle").textContent=c.task||chosen;$("category").value=review?.category||"待确认";$("note").value=review?.note||"";$("casejson").textContent=JSON.stringify(c,null,2);};
$("closecase").onclick=()=>{$("caseinfo").hidden=true;chosen=null;};
async function action(name,data={}){try{await api("/api/runs/"+selected+"/"+name,data);await refresh();}catch(e){showError(e);}}
$("save").onclick=()=>action("review",{case:chosen,category:$("category").value,note:$("note").value});
$("baseline").onclick=()=>action("baseline");$("cancel").onclick=()=>action("cancel");$("export").onclick=()=>{let url=URL.createObjectURL(new Blob([JSON.stringify(current,null,2)],{type:"application/json"}));let a=document.createElement("a");a.href=url;a.download=selected+".json";a.click();URL.revokeObjectURL(url);};
$("download").onclick=()=>{window.location.href="/api/runs/"+selected+"/artifact/report.html";};$("filter").onchange=overview;$("refresh").onclick=refresh;
function form(){let live=$("kind").value==="live";$("suite").innerHTML=(live?[["glm-20","GLM-5.3-Flash"],["deepseek-20","DeepSeek Flash"]]:[["all","全部 148 项"],["react","ReAct 与预算（33）"],["context","上下文压缩（26）"],["tree","对话树（17）"],["core","核心行为"],["coding","编程验收"],["judge","判分器"],["pipeline","执行流程"]]).map(([v,t])=>'<option value="'+v+'">'+t+'</option>').join("");$("confirmrow").hidden=!live;$("confirm").checked=false;$("launchhint").textContent=live?"使用服务器已配置的密钥，实际消耗额度。":"使用本地模拟服务，执行真实工具和业务测试。";$("submit").disabled=live&&!liveEnabled;}
$("new").onclick=()=>{$("kind").value="offline";form();$("launch").showModal();};$("kind").onchange=form;
$("submit").onclick=async e=>{e.preventDefault();try{let r=await api("/api/runs",{kind:$("kind").value,suite:$("suite").value,confirm:$("confirm").checked});$("launch").close();selected=r.id;chosen=null;$("caseinfo").hidden=true;view="runs";await refresh();}catch(e){showError(e);$("launch").close();}};
refresh();setInterval(refresh,2500);
