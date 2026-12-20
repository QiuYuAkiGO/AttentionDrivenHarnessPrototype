"""Exercise VRlite's real mouse handlers twice and compare the complete inventory."""
import argparse
from html import escape
import json
import os
from pathlib import Path
import shutil
import subprocess

from prepare import PROJECT


def catalogue(out):
    reports = [json.loads((out / mode / "items.json").read_bytes()) for mode in ("centre", "cursor")]
    objects = reports[0]["rows"]
    rooms = sorted({obj["room"] for obj in objects.values()})
    assets = len({obj["asset"] for obj in objects.values()})
    choices = "".join(f"<option>{escape(room)}</option>" for room in rooms)
    rows = []
    for key, obj in sorted(objects.items(), key=lambda pair: (pair[1]["room"], pair[1]["name"], pair[0])):
        cells = []
        for report in reports:
            result = report["rows"].get(key, {})
            status = "通过" if result.get("placed") and result.get("restored") else "待核对"
            cells.append(f"<td>{status}</td>")
        rows.append(f'<tr><td>{escape(obj["room"])}</td><td>{escape(obj["name"])}'
                    f'<small>{escape(key)}</small></td>{"".join(cells)}</tr>')
    page = f"""<!doctype html><html lang="zh-CN"><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1"><title>天空岛 · 可移动物品</title>
<style>body{{max-width:1000px;margin:auto;padding:28px 4vw;background:#f7faf9;color:#16323e;
font:16px/1.6 'Microsoft YaHei',sans-serif}}h1{{margin:0}}a,em{{color:#006256}}small{{display:block;
font:12px monospace;color:#526372;overflow-wrap:anywhere}}input,select{{padding:10px;font:inherit;
border:1px solid #cbd6d3;max-width:95%;border-radius:8px}}header{{background:#f7faf9;position:sticky;top:0;
padding:12px 0}}table{{border-collapse:collapse;width:100%;background:white}}th,td{{padding:10px;
border-bottom:1px solid #e1e9e9;text-align:left}}th{{background:#133949;color:white}}
td:nth-child(n+3){{color:#006256}}@media(max-width:600px){{th,td{{font-size:13px;padding:6px}}}}</style>
<h1>天空岛 · 手动拿放清单</h1><p>雾蓝庄园共有 {len(rooms)} 个区域登记了 {assets} 种可移动资源。
每件都通过两种鼠标操作实际拿起、放到空地、撤销并核对原位。统计来自 Godot 自动输入测试。</p>
<a href="centre/items.json">准星记录</a>　<a href="cursor/items.json">光标记录</a>　<a href="summary.json">汇总数据</a>
<header><select id="room" aria-label="区域"><option value="">全部区域</option>{choices}</select>
<input id="q" type="search" placeholder="搜物品名称或编号" aria-label="搜物品"><em id="count"></em></header>
<table><thead><tr><th>所在区域</th><th>物品与场景编号</th><th>准星</th><th>光标</th></tr></thead>
<tbody>{''.join(rows)}</tbody></table>
<script>
const room = document.querySelector('#room'), q = document.querySelector('#q');
function filterRows() {{
  let visible = 0;
  for(const row of document.querySelectorAll('tbody tr')) {{
    row.hidden = !!room.value && row.cells[0].textContent !== room.value ||
      !row.cells[1].textContent.toLowerCase().includes(q.value.trim().toLowerCase());
    visible += !row.hidden;
  }}
  document.querySelector('#count').textContent = '　' + visible + ' / {len(objects)} 件';
}}
room.onchange = q.oninput = filterRows;
filterRows();
</script></html>"""
    (out / "items.html").write_text(page, encoding="utf-8")


def check(godot, out):
    ids = None
    summary = {}
    for mode in ("centre", "cursor"):
        folder = out / mode
        folder.mkdir(parents=True)
        cmd = [godot, "--audio-driver", "Dummy", "--headless", "--path", PROJECT,
               "--fixed-fps", "60", "--log-file", folder / "godot.log",
               "--", "--no-registry", "--item-coverage"]
        if mode == "cursor":
            cmd.append("--cursor")
        with (folder / "run.log").open("wb") as log:
            subprocess.run(cmd, check=True, stdout=log, stderr=subprocess.STDOUT, timeout=90,
                           creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
                           env=dict(os.environ, ARDY_TEST_OUT=str(folder), ARDY_ROOM=""))
        if "SCRIPT ERROR" in (folder / "godot.log").read_text("utf-8"):
            raise RuntimeError("Script error during " + mode)
        audit = json.loads((folder / "items.json").read_bytes())
        access = json.loads((folder / "access.json").read_bytes())
        items = audit["rows"]
        if ids is None:
            ids = set(items)
        if (audit["failures"] or audit["mode"] != mode or not ids or set(items) != ids
                or {r["id"] for r in access if r["foot"]} != ids
                or any(audit[k] != len(ids) for k in ("items", "picked", "placed", "restored"))):
            raise RuntimeError("Incomplete " + mode + " test")
        summary[mode] = {k: v for k, v in audit.items() if k != "rows"}
        summary[mode].update(assets=len({r["asset"] for r in items.values()}),
                             rooms=len({r["room"] for r in access}))
    data = json.dumps(summary, ensure_ascii=False, indent=2)
    (out / "summary.json").write_text(data, encoding="utf-8")
    catalogue(out)
    print(data)


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--godot", default=shutil.which("godot"))
    ap.add_argument("--out", required=True, type=Path)
    args = ap.parse_args()
    check(Path(args.godot).resolve(strict=True), args.out.resolve())
