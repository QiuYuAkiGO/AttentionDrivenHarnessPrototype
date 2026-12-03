"""Render the actual paired answers, fixed rubric and original messages in one offline HTML report."""

import argparse
import json
import sqlite3
from contextlib import closing
from pathlib import Path

from intuition import load_intuition
from pilot import case_suite
from runtime import ROOT, sha, write_json


def load(path):
    return json.loads(path.read_text(encoding="utf-8"))


def ledger(run, name):
    path = (run / name / "ledger/memory.sqlite").resolve()
    return closing(sqlite3.connect(path.as_uri() + "?mode=ro", uri=True))


def check_stores(run, corpus):
    source_query = """SELECT r.id,r.conversation,v.revision,v.body FROM records r JOIN revisions v
                      ON r.id=v.record_id WHERE r.kind='observation' ORDER BY r.id,v.revision"""
    documents = []
    with ledger(run, "native-db") as native, ledger(run, "wiki-db") as wiki:
        originals = native.execute(source_query).fetchall()
        if (
            len(originals) != len(corpus)
            or originals != wiki.execute(source_query).fetchall()
        ):
            raise ValueError(
                "native and enhanced databases have different original histories"
            )
        refs = {
            event: (rid, rev)
            for event, rid, rev in wiki.execute(
                "SELECT event,record_id,revision FROM receipts"
            )
        }
        for manifest in sorted((run / "wiki").rglob("manifest.json")):
            snapshot = load(manifest)
            visible = {
                e["event_id"]
                for e in corpus[: snapshot["step"]]
                if e["scope"] == snapshot["scope"]
            }
            for name, detail in snapshot["files"].items():
                key = detail["ref"]
                (body_text,) = wiki.execute(
                    "SELECT body FROM revisions WHERE record_id=? AND revision=?",
                    (key["record_id"], key["revision"]),
                ).fetchone()
                body = json.loads(body_text)
                local = (manifest.parent / (name + ".md")).read_bytes()
                if local != body["content"].encode() or sha(local) != detail["sha256"]:
                    raise ValueError("wiki copy drift: " + name)
                if not set(detail["evidence"]) <= visible:
                    raise ValueError("future or foreign evidence in a wiki snapshot")
                if {(r["record_id"], r["revision"]) for r in body["source_refs"]} != {
                    refs[label] for label in detail["evidence"]
                }:
                    raise ValueError("stored source revision mismatch: " + name)
                documents.append(
                    {
                        "step": snapshot["step"],
                        "scope": snapshot["scope"],
                        "name": name,
                        "markdown": body["content"],
                    }
                )
    return documents


def collect(run, corpus, cases):
    summary, protocol, answers = (
        load(run / name) for name in ("summary.json", "protocol.json", "answers.json")
    )
    calls = [
        json.loads(line)
        for line in (run / "model.jsonl").read_text(encoding="utf-8").splitlines()
    ]
    by_id = {c["id"]: c for c in cases}
    documents = check_stores(run, corpus)
    for row in answers:
        case = by_id[row["id"]]
        permitted = {
            e["event_id"]
            for e in corpus[: case["after"]]
            if e["scope"] == case["scope"]
        }
        if not set(row["read"]) <= permitted:
            raise ValueError("out-of-scope or future original delivered")
    for call in calls:
        material = json.loads(call["messages"][-1]["content"])
        if {
            "answerable",
            "required",
            "forbidden",
            "gold",
            "expected",
            "rationale",
            "evidence_sets",
        } & set(material):
            raise ValueError("scoring data entered model payload")
        if call["tag"].startswith("build/") and any(
            c["question"] in call["messages"][-1]["content"] for c in cases
        ):
            raise ValueError("evaluation question entered organizer payload")
    if len(answers) != 2 * len(cases) or len(
        {(r["id"], r["arm"]) for r in answers}
    ) != len(answers):
        raise ValueError("incomplete paired run")
    audit = {
        "pairs": len(cases),
        "model_calls": len(calls),
        "checked_wiki_files": len(documents),
        "identical_native_histories": len(corpus),
        "out_of_scope_reads": 0,
        "gold_fields_in_model_payloads": 0,
        "test_questions_in_builds": 0,
        "unverifiable_citations": sum(len(r["invalid_citations"]) for r in answers),
    }
    write_json(run / "audit.json", audit)
    return {
        "summary": summary,
        "audit": audit,
        "answers": answers,
        "documents": documents,
        "model": protocol["configured_model"],
        "lookup_limit": protocol.get("lookup_limit", 2),
    }


TEMPLATE = r"""<!doctype html><html lang="zh-CN"><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1"><title>Memory v2 印象文档对照</title>
<style>
:root{color-scheme:light dark;--bg:#f7f8f6;--panel:#fff;--ink:#192623;--dim:#50625a;--line:#cbd6ce;--accent:#175d4e}
@media(prefers-color-scheme:dark){:root{--bg:#17201d;--panel:#202b27;--ink:#edf2ee;--dim:#b0c0b6;--line:#41544b;--accent:#94d6b9}}
*{box-sizing:border-box}body{margin:0;background:var(--bg);color:var(--ink);font:15px/1.65 'Segoe UI','Microsoft YaHei',sans-serif}
main{max-width:1080px;margin:auto;padding:28px 24px 60px}h1{font-size:24px;margin:0}h2{font-size:18px;margin:24px 0 8px}
h3{font-size:16px;margin:0 0 8px}p{margin:8px 0}.dim,small{color:var(--dim)}select,button{font:inherit;color:inherit;background:var(--panel);border:1px solid var(--line);border-radius:4px;padding:5px 9px}button{cursor:pointer}
.top{display:flex;justify-content:space-between;align-items:center;gap:18px;flex-wrap:wrap}.metrics{width:100%;border-collapse:collapse}.metrics th,.metrics td{text-align:left;border-bottom:1px solid var(--line);padding:7px 12px 7px 0}.tabwrap{overflow-x:auto}
.controls{display:flex;gap:8px;align-items:center;flex-wrap:wrap}.controls label{display:flex;gap:6px;align-items:center;min-width:0;max-width:100%;white-space:nowrap}.controls select{min-width:0;max-width:100%}.cols{display:grid;grid-template-columns:1fr 1fr;gap:16px;margin:12px 0}.answer{border:1px solid var(--line);background:var(--panel);padding:15px}
.grade{color:var(--accent);font-weight:650}.answer p{overflow-wrap:anywhere}summary{font-weight:600;cursor:pointer}details{padding:8px 0;border-bottom:1px solid var(--line)}code{font-size:.85em}li{margin:6px 0}#wiki-text{border-left:3px solid var(--line);padding:6px 12px;white-space:pre-wrap;overflow-wrap:anywhere;font-size:.9em}
@media(max-width:700px){main{padding:16px 12px}.cols{grid-template-columns:1fr}.metrics th,.metrics td{white-space:nowrap}.top{gap:6px}}
</style><main>
<div class="top"><h1>Memory v2 印象文档对照</h1><label>实验条件 <select id="run"></select></label></div>
<p class="dim" id="method"></p>
<div class="tabwrap"><table class="metrics"><thead><tr><th>条件</th><th id="blind-column" hidden>语义盲评通过</th><th id="content-column">内容合格</th><th>引用合格</th><th id="joint-column">两项均合格</th><th>问答输入 tokens</th><th>问答耗时中位数</th></tr></thead><tbody id="scores"></tbody></table></div>
<p id="build" class="dim"></p>
<h2>逐题对照</h2><div class="controls"><label>题目 <select id="case"></select></label><button id="prev">上一题</button><button id="next">下一题</button></div>
<h2 id="question"></h2><p class="dim" id="scope"></p>
<details id="chat-panel" open hidden><summary>提问时群里已经发出的消息</summary><ul id="chat"></ul></details>
<p id="expected" hidden></p><p id="rationale" class="dim" hidden></p><div id="answers" class="cols"></div>
<details open><summary>评分依据与原始消息</summary><p id="rubric"></p><ul id="sources"></ul></details>
<details><summary>查看这道题当时的印象文档</summary><div class="controls"><label>文件 <select id="wiki-file"></select></label></div><pre id="wiki-text"></pre></details>
<details id="budget-panel" hidden><summary id="budget-title"></summary><p class="dim">沿用完整接入轮各组实际给出的检索计划和同版专题，各组重新选择并回读原话，再重新作答。</p><div id="budget-results" class="cols"></div></details>
<details><summary>计分与适用范围</summary><p>词面规则检查可答状态、必需短语与禁用短语。引用合格要求本轮回读了引用的原话，并覆盖出题方认可的一组充分出处。日常交接按认领和后续对话默认采信。</p><p id="evaluation-notes"></p></details>
</main><script id="data" type="application/json">__DATA__</script>
<script>
const data=JSON.parse(document.querySelector('#data').textContent), el=id=>document.getElementById(id);
const armNames={native:'原生 Memory v2',wiki:'Memory v2 + 印象文档'};
function cell(parent,tag,text,cls=''){const n=document.createElement(tag);n.className=cls;n.textContent=text;parent.append(n);return n}
function option(parent,label,value){const o=cell(parent,'option',label);o.value=value}
for(const mode of Object.keys(data.runs))option(el('run'),mode==='integrated'?'完整接入':'共用原文检索视图',mode);
el('run').parentElement.hidden=Object.keys(data.runs).length===1;
const intuition=data.suite==='intuition';
if(intuition){document.title=document.querySelector('h1').textContent='群聊直觉测试';el('content-column').textContent='词面合格';el('joint-column').textContent='词面与引用均合格'}
data.cases.forEach((c,i)=>option(el('case'),(i+1)+' / '+data.cases.length+'　'+(intuition?c.title+' · '+c.at.slice(11,16):c.question),i));
const verdictNames={pass:'通过',fail:'未通过',ambiguous:'待人工判定'};
function render(){
 const mode=el('run').value,r=data.runs[mode], idx=Number(el('case').value), c=data.cases[idx];
 const caseCount=data.cases.length;
 const review=mode==='integrated'?data.review:null;
 el('blind-column').hidden=!review;
 el('evaluation-notes').textContent=(review?'语义盲评由另一个 Antigravity CLI 会话按冻结的原话和判据完成，评审时隐藏版本、检索轨迹及机器得分。':'')+'时延来自本次串行回放，包含网络等待。';
 el('method').textContent=(mode==='integrated'?'完整接入时，两组各自从自己的 v2 数据库检索，增强组的数据库同时保存原话和专题。':'控制实验中，两组共用原生 v2 的原话检索视图，增强组另外读取已发布的专题。')+'　模型 '+r.model+' · '+caseCount+' 道题 · 各检索渠道最多 '+r.lookup_limit+' 项。';
 el('scores').replaceChildren();for(const arm of ['native','wiki']){
   const s=r.summary[arm],tr=cell(el('scores'),'tr',''), values=[armNames[arm]];
   if(review)values.push(Object.values(review.judgments).filter(pair=>pair[arm].verdict==='pass').length+'/'+caseCount);
   values.push(s.content+'/'+caseCount,s.evidence+'/'+caseCount,s.passed+'/'+caseCount,s.prompt_tokens.toLocaleString(),(s.median_ms/1000).toFixed(2)+' 秒');
   values.forEach(v=>cell(tr,'td',v));
 }
 const b=r.summary.build;el('build').textContent='另计后台整理 '+b.calls+' 次模型调用，输入 '+b.prompt_tokens.toLocaleString()+'、输出 '+b.completion_tokens.toLocaleString()+' tokens。已核对 '+r.audit.checked_wiki_files+' 份索引或专题快照。';
 el('question').textContent=c.question;el('scope').textContent=c.scope+'　·　已到达 '+c.after+' 条原始事件　·　'+(c.answerable?'金标为可以回答':'金标为资料不足');
 el('chat-panel').hidden=el('expected').hidden=el('rationale').hidden=!intuition;
 if(intuition){
   const arrived=data.events.slice(c.start,c.after).filter(e=>e.scope===c.scope);
   el('scope').textContent=c.room+'　·　'+c.at.slice(0,16).replace('T',' ')+'（北京时间）　·　当时本群可见 '+arrived.length+' 条消息';
   el('chat').replaceChildren();
   for(const e of arrived)cell(el('chat'),'li',e.occurred_at.slice(5,16).replace('T',' ')+'　'+e.speaker+'　'+e.content+(e.reply_event?'　↳ '+e.reply_event:'')+'　〔'+e.event_id+'〕');
   el('expected').textContent='参考回答　'+c.expected;
   el('rationale').textContent='判断依据　'+c.rationale;
 }
 const evidenceSets=c.evidence_sets||[c.evidence];
 el('answers').replaceChildren();let ids=new Set(evidenceSets.flat());
 for(const arm of ['native','wiki']){const x=r.answers.find(a=>a.id===c.id&&a.arm===arm),v=cell(el('answers'),'article','','answer');
 cell(v,'h3',armNames[arm]);cell(v,'p',x.answer);
 if(review){const judged=review.judgments[c.id][arm];cell(v,'div','语义盲评'+verdictNames[judged.verdict],'grade');cell(v,'p',judged.reason)}
 cell(v,'div',(intuition?'词面':'内容')+(x.grade.content?'合格':'未达标')+' · 引用'+(x.grade.evidence?'合格':'未达标'),'grade');
 cell(v,'small','引用的原话　'+(x.cited.join('、')||'无'));if(x.opened.length)cell(v,'div','打开的专题　'+x.opened.join('、'),'dim');
 const trace=cell(v,'details','');cell(trace,'summary','检索与回读');
 if(x.used_queries?.length)cell(trace,'p','执行的检索词　'+x.used_queries.join('、'));
 if(x.used_cards.length)cell(trace,'p','打开的原生卡片　'+x.used_cards.join('、'));
 cell(trace,'p','实际回读的原话　'+(x.read.join('、')||'无'));
 if(x.grade.missing_refs.length)cell(v,'p','缺少的出处　'+x.grade.missing_refs.join('、'),'dim');
 x.cited.forEach(k=>ids.add(k));}
 el('rubric').textContent='可接受的出处组合　'+evidenceSets.map(group=>group.join('、')||'无').join('　或　')+'。回答要求　'+(c.required.map(g=>g.join(' / ')).join('；')||'识别资料不足。');
 el('sources').replaceChildren();for(const k of ids){let src=data.events.find(e=>e.event_id===k);if(src){cell(el('sources'),'li',k+'　'+src.speaker+'　'+src.content)}}
 const files=r.documents.filter(d=>d.step===c.after&&d.scope===c.scope), picker=el('wiki-file'), previous=picker.value;
 picker.replaceChildren();for(const file of files)option(picker,file.name+'.md',file.name);
 picker.value=files.some(f=>f.name===previous)?previous:'_index';
 picker.onchange=()=>{el('wiki-text').textContent=files.find(f=>f.name===picker.value)?.markdown||''};picker.onchange();
 const budget=data.budget;el('budget-panel').hidden=mode!=='integrated'||!budget||c.id!==budget.case;
 if(budget)el('budget-title').textContent='本题将原生检索额度设为 '+budget.native_limit+' 项后的结果';
 el('budget-results').replaceChildren();if(!el('budget-panel').hidden){for(const arm of ['native','wiki']){
 let x=budget.arms[arm],v=cell(el('budget-results'),'article','','answer');cell(v,'h3',armNames[arm]);
 cell(v,'p',x.answer);cell(v,'div','回读　'+x.read.join('、'),'dim');cell(v,'div','引用　'+x.cited.join('、'),'dim');}}
 el('prev').disabled=idx===0;el('next').disabled=idx===data.cases.length-1;
}
function showCase(index){
 el('case').selectedIndex=index;
 const hash='#'+encodeURIComponent(data.cases[index].id);
 if(location.hash!==hash)location.hash=hash;
 render();
}
function restoreCase(){
 const index=data.cases.findIndex(c=>'#'+encodeURIComponent(c.id)===location.hash);
 el('case').selectedIndex=Math.max(0,index);render();
}
el('run').onchange=render;el('case').onchange=()=>showCase(el('case').selectedIndex);
el('prev').onclick=()=>showCase(el('case').selectedIndex-1);el('next').onclick=()=>showCase(el('case').selectedIndex+1);
window.addEventListener('hashchange',restoreCase);restoreCase();
</script></html>"""


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--integrated", type=Path, required=True)
    parser.add_argument("--shared", type=Path)
    parser.add_argument(
        "--review",
        type=Path,
        help="blinded semantic judgments for these exact integrated answers",
    )
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument(
        "--budget", type=Path, help="additional replay result for one existing case"
    )
    parser.add_argument(
        "--memory", type=Path, default=ROOT.parent / "neuralcloud-memory"
    )
    args = parser.parse_args()
    protocol = load(args.integrated / "protocol.json")
    paths = {"integrated": args.integrated}
    if args.shared:
        shared_protocol = load(args.shared / "protocol.json")
        keys = ("suite", "case_sha256", "extra_case_sha256")
        if any(shared_protocol.get(key) != protocol.get(key) for key in keys):
            raise ValueError("paired reports require the same case suite")
        paths["shared"] = args.shared
    if protocol.get("suite") == "intuition":
        events, cases, _, source = load_intuition()
        if source["case_sha256"] != protocol["case_sha256"]:
            raise ValueError("the current scenarios do not match this replay")
    else:
        events = load(args.memory / "tests/fixtures/stage34-zh.json")["events"]
        cases = case_suite(protocol.get("extra_case_sha256"))
    runs = {mode: collect(path, events, cases) for mode, path in paths.items()}
    review = load(args.review) if args.review else None
    if review and (
        review["answers_sha256"] != sha((args.integrated / "answers.json").read_bytes())
        or review["case_sha256"] != protocol["case_sha256"]
    ):
        raise ValueError("the blind review refers to different answers")
    payload = json.dumps(
        {
            "events": events,
            "cases": cases,
            "runs": runs,
            "suite": protocol.get("suite"),
            "review": review,
            "budget": load(args.budget) if args.budget else None,
        },
        ensure_ascii=False,
    ).replace("<", "\\u003c")
    args.out.write_text(TEMPLATE.replace("__DATA__", payload), encoding="utf-8")
