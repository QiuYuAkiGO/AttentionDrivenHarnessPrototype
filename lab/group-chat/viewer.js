"use strict";
const $ = (id) => document.getElementById(id);
const bundle = JSON.parse($("observations").textContent);
const runs = bundle.runs;
const fmt = new Intl.DateTimeFormat("zh-CN", {
  timeZone: "Asia/Shanghai",
  hour: "2-digit",
  minute: "2-digit",
  second: "2-digit",
  hour12: false,
});
const sec = (ms) => (ms / 1000).toFixed(2) + " 秒";
const stateNames = { DONE: "一次成稿", OBSERVED: "群友闲聊", WAIT: "资料待补" };
const el = (tag, cls, value) => {
  const node = document.createElement(tag);
  if (cls) node.className = cls;
  if (value !== undefined) node.textContent = value;
  return node;
};
const opt = (value, text) => {
  const node = el("option", "", text);
  node.value = value;
  return node;
};
function downloadJson(filename, data) {
  const url = URL.createObjectURL(
    new Blob([JSON.stringify(data, null, 2)], { type: "application/json" }),
  );
  const link = el("a");
  link.href = url;
  link.download = filename;
  link.click();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}
function ids(keys, sources) {
  return keys.map((key) => sources[key]?.id || key).join("、") || "无";
}
function chatLine(entry, sources) {
  const src = sources[entry.event];
  const time = fmt.format(new Date(entry.at)) + " · +" + sec(entry.ms);
  if (entry.kind === "arrival" || entry.kind === "committed") {
    const assistant = entry.kind === "committed";
    const li = el("li", assistant ? "assistant" : "member");
    const meta = el("div", "chat-meta");
    meta.append(
      el("b", "", assistant ? "助理" : src.sender),
      el("span", "", time),
      el("span", "", assistant ? "处理 " + src.id : src.id),
    );
    li.append(meta);
    if (!assistant && src.replyTo) {
      const quoted = Object.values(sources).find(
        (m) => m.groupId === src.groupId && m.id === src.replyTo,
      );
      li.append(
        el(
          "span",
          "quote",
          "引用 " +
            src.replyTo +
            (quoted
              ? " · " + quoted.sender + "　" + quoted.text.slice(0, 56)
              : ""),
        ),
      );
    }
    li.append(el("div", "bubble", assistant ? entry.value : src.text));
    return li;
  }
  if (entry.kind === "lab_typing") {
    return el(
      "li",
      "system",
      time + "　" + entry.sender + (entry.active ? " 正在输入" : " 停止输入"),
    );
  }
  const li = el("li", "trace");
  const info = el("details");
  info.dataset.seq = entry.seq;
  if (entry.kind === "dispatch" || entry.kind === "score_request") {
    const exec = entry.kind === "dispatch";
    info.append(
      el(
        "summary",
        "",
        time +
          "　" +
          (exec ? "开始执行 " + src.id : "批量评分") +
          "　·　原文 " +
          ids(entry.raw, sources),
      ),
    );
    if (exec) {
      if (src.replyTo) {
        const quotedTextPresent = entry.raw.some(
          (id) =>
            sources[id]?.groupId === src.groupId &&
            sources[id]?.id === src.replyTo,
        );
        info.append(
          el(
            "p",
            "",
            "引用的 " +
              src.replyTo +
              (quotedTextPresent
                ? " 原文在本次执行输入中。"
                : " 仅有引用 ID，本次执行输入缺少其原文。"),
          ),
        );
      }
      info.append(el("p", "", "当时本群已到达　" + ids(entry.inRoom, sources)));
      info.append(
        el("p", "", "共享现场的历史回执　" + ids(entry.priorReplies, sources)),
      );
      if (entry.typing.length)
        info.append(el("p", "", "正在输入　" + entry.typing.join("、")));
    }
    for (const id of entry.raw)
      if (sources[id]) {
        info.append(
          el(
            "p",
            "rawline",
            sources[id].id +
              " · " +
              sources[id].sender +
              "　" +
              sources[id].text,
          ),
        );
      }
  } else if (entry.kind === "score_applied") {
    info.append(
      el("summary", "", time + "　" + src.id + " → " + entry.status),
      el("p", "", entry.reason),
    );
  } else {
    info.append(
      el("summary", "", time + "　" + entry.kind),
      el("p", "", entry.reason || ""),
    );
  }
  li.append(info);
  return li;
}
function paintLog(target, events, sources) {
  const open = new Set(
    [...target.querySelectorAll("details[open]")].map((d) => d.dataset.seq),
  );
  target.replaceChildren(...events.map((e) => chatLine(e, sources)));
  for (const detail of target.querySelectorAll("details"))
    detail.open = open.has(detail.dataset.seq);
}
function primaryEvent(e) {
  return (
    e.kind === "arrival" || e.kind === "committed" || e.kind === "lab_typing"
  );
}
function eventVisible(e) {
  if (primaryEvent(e)) return true;
  if (e.kind === "dispatch") return $("showWork").checked;
  if (e.kind === "score_request" || e.kind === "score_applied")
    return $("showScore").checked;
  return true;
}

let provider = runs.some((r) => r.provider === "cloud")
  ? "cloud"
  : runs[0].provider;
let scene = null,
  run,
  position = 0,
  cursor = Infinity,
  playing = false,
  lastFrame = 0,
  logKey = "";
function stop() {
  playing = false;
  $("play").textContent = "播放";
}
function paintEpisodes() {
  const box = $("episodes");
  box.replaceChildren();
  if (!run.episodes?.length) return;
  if (position < run.endMs) {
    box.append(el("p", "subtitle", "播放结束后显示整段核对结果。"));
    return;
  }
  for (const episode of run.episodes) {
    const section = el("section", "episode");
    section.append(
      el("h3", "", stateNames[episode.expected]),
      el("p", "members", ids(episode.members, run.sources)),
    );
    if (episode.firstDispatchMs !== null) {
      section.append(
        el(
          "p",
          "fact",
          "末条到达 " +
            sec(episode.lastArrivalMs) +
            "，首次开工 " +
            sec(episode.firstDispatchMs) +
            "。",
        ),
      );
      if (episode.earlyDispatches.length)
        section.append(
          el(
            "p",
            "fact issue",
            "提前开工 " + sec(episode.lastArrivalMs - episode.firstDispatchMs),
          ),
        );
      if (episode.firstArrivedOutsideRaw.length)
        section.append(
          el(
            "p",
            "terms",
            "首次执行的原文没有收录已到达的 " +
              ids(episode.firstArrivedOutsideRaw, run.sources),
          ),
        );
    }
    const count = episode.replySeqs.length;
    section.append(
      el(
        "p",
        "fact" + (episode.expected !== "DONE" && count ? " issue" : ""),
        "已提交 " +
          count +
          " 条回执，末条到达前 " +
          episode.earlyReplies.length +
          " 条。",
      ),
    );
    if (episode.expected === "DONE") {
      section.append(
        el(
          "p",
          "terms",
          episode.matchingReplySeqs.length
            ? "末条到达后有回执满足全部指定字串。"
            : "末条到达后，没有一条回执满足全部指定字串。",
        ),
      );
      if (episode.lastMissing.length)
        section.append(
          el("p", "terms", "末条回执缺少　" + episode.lastMissing.join("、")),
        );
      if (episode.lastForbidden.length)
        section.append(
          el(
            "p",
            "terms",
            "末条回执提及排除词　" + episode.lastForbidden.join("、"),
          ),
        );
    }
    box.append(section);
  }
}
function paint() {
  $("position").textContent = sec(position) + " / " + sec(run.endMs || 0);
  $("scrub").value = position;
  const entries = (run.timeline || []).filter(
    (e) =>
      eventVisible(e) &&
      (e.ms < position || (e.ms === position && e.seq <= cursor)),
  );
  const key = entries.map((e) => e.seq).join(",");
  if (key !== logKey) {
    paintLog($("timeline"), entries, run.sources);
    logKey = key;
  }
  const roundDone = position >= (run.endMs || 0);
  if ($("episodes").dataset.done !== String(roundDone)) {
    paintEpisodes();
    $("episodes").dataset.done = String(roundDone);
  }
}
function chooseRun(chosen) {
  stop();
  run = chosen;
  position = run.endMs || 0;
  cursor = Infinity;
  logKey = "#";
  $("sceneTitle").textContent = run.title;
  const people = [
    ...new Set(Object.values(run.sources || {}).map((m) => m.sender)),
  ];
  $("sceneMeta").textContent =
    run.evidence === "COMPLETE"
      ? people.join("、") +
        "　·　" +
        Object.keys(run.sources).length +
        " 条群消息　·　" +
        (run.provider === "cloud" ? run.models.join("、") : "本地虚拟时钟")
      : "本轮证据不完整，汇总时已排除。";
  $("scrub").max = position;
  $("episodes").dataset.done = "";
  paint();
}
function chooseCase(id) {
  scene = id;
  const candidates = runs.filter(
    (r) => r.provider === provider && r.caseId === scene,
  );
  $("round").replaceChildren(
    ...candidates.map((r, i) =>
      opt(
        i,
        "第 " +
          r.round +
          " 轮" +
          (new Set(candidates.map((v) => v.variant)).size > 1
            ? " · 版本 " + r.variant
            : ""),
      ),
    ),
  );
  $("round").onchange = () => chooseRun(candidates[Number($("round").value)]);
  for (const btn of $("cases").children)
    btn.setAttribute("aria-pressed", String(btn.dataset.case === id));
  chooseRun(candidates[0]);
}
function selectProvider() {
  const distinct = [
    ...new Map(
      runs.filter((r) => r.provider === provider).map((r) => [r.caseId, r]),
    ).values(),
  ];
  $("cases").replaceChildren(
    ...distinct.map((r) => {
      const button = el("button", "case", r.title);
      button.dataset.case = r.caseId;
      button.onclick = () => chooseCase(r.caseId);
      return button;
    }),
  );
  const stats = bundle.totals[provider];
  $("totals").replaceChildren(
    el("strong", "", stats.early + " / " + stats.done),
    el("p", "", "需交付的经历在末条到达前开工"),
    el("p", "", stats.complete + " 场完整运行"),
  );
  chooseCase(
    distinct.some((r) => r.caseId === scene) ? scene : distinct[0].caseId,
  );
}
function frame(now) {
  if (!playing) return;
  position = Math.min(
    run.endMs,
    position + (now - lastFrame) * Number($("speed").value),
  );
  lastFrame = now;
  cursor = Infinity;
  paint();
  if (position >= run.endMs) stop();
  else requestAnimationFrame(frame);
}
$("provider").replaceChildren(
  ...Object.keys(bundle.totals).map((p) =>
    opt(p, p === "cloud" ? "DeepSeek 云端" : "本地模拟"),
  ),
);
$("provider").value = provider;
$("provider").onchange = () => {
  provider = $("provider").value;
  selectProvider();
};
$("play").onclick = () => {
  if (playing) return stop();
  if (!run.endMs) return;
  if (position >= run.endMs) {
    position = 0;
    cursor = Infinity;
    paint();
  }
  playing = true;
  $("play").textContent = "暂停";
  lastFrame = performance.now();
  requestAnimationFrame(frame);
};
$("step").onclick = () => {
  stop();
  if (position >= run.endMs) {
    position = 0;
    cursor = -1;
  }
  const next = (run.timeline || []).find(
    (e) =>
      eventVisible(e) &&
      (e.ms > position || (e.ms === position && e.seq > cursor)),
  );
  position = next ? next.ms : run.endMs;
  cursor = next ? next.seq : Infinity;
  paint();
};
$("scrub").oninput = () => {
  stop();
  position = Number($("scrub").value);
  cursor = Infinity;
  paint();
};
$("showWork").onchange = paint;
$("showScore").onchange = paint;
selectProvider();

let liveMode = false,
  online = false,
  session = null,
  pending = Promise.resolve(),
  activeSender = null,
  timer;
async function api(path, data) {
  const options = data
    ? {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify(data),
      }
    : {};
  const response = await fetch("/api/live" + path, options);
  const result = await response.json();
  if (!response.ok) throw new Error(result.error || "请求未完成");
  return result;
}
function status(message) {
  $("liveStatus").textContent = message;
}
let liveLogKey = "";
function drawLive(data) {
  $("liveProvider").textContent =
    data.provider === "cloud"
      ? "DeepSeek 云端 · 串行原型"
      : "本地模拟模型 · 串行原型";
  if (!data.id) return;
  if (!session || session.id !== data.id) {
    activeSender = null;
    liveLogKey = "";
  }
  session = data;
  $("liveTitle").textContent = data.group;
  $("send").disabled = false;
  const messages = Object.values(data.sources);
  $("download").hidden = !messages.length;
  const key =
    data.id +
    "-" +
    (data.timeline.at(-1)?.seq || 0) +
    "-" +
    data.timeline.length;
  if (key === liveLogKey) return;
  liveLogKey = key;
  const previous = $("quote").value;
  $("quote").replaceChildren(
    opt("", "直接发言"),
    ...messages.map((m) =>
      opt(m.id, m.id + " · " + m.sender + "　" + m.text.slice(0, 24)),
    ),
  );
  if (data.sources[previous]) $("quote").value = previous;
  paintLog(
    $("liveTimeline"),
    data.timeline.filter((e) => primaryEvent(e) || e.kind === "dispatch"),
    data.sources,
  );
}
async function syncLive() {
  if (!liveMode) return;
  try {
    const data = await api("");
    online = true;
    drawLive(data);
    if (!data.id) status("先创建群聊，再以不同成员身份逐条发言。");
    return true;
  } catch (e) {
    status(
      online
        ? e.message
        : "实时发言需要运行本地观察台服务。已保存的实验可在“实验回放”查看。",
    );
    return false;
  }
}
function enqueue(fn) {
  pending = pending.then(fn).catch((e) => status(e.message));
  return pending;
}
function tab(useLive) {
  liveMode = useLive;
  stop();
  clearInterval(timer);
  $("review").hidden = useLive;
  $("live").hidden = !useLive;
  $("toReview").setAttribute("aria-pressed", String(!useLive));
  $("toLive").setAttribute("aria-pressed", String(useLive));
  if (useLive)
    syncLive().then((ok) => {
      if (ok && liveMode) timer = setInterval(syncLive, 900);
    });
}
$("toReview").onclick = () => tab(false);
$("toLive").onclick = () => tab(true);
$("newGroup").onsubmit = (e) => {
  e.preventDefault();
  enqueue(async () => {
    if (!online && !(await syncLive())) return;
    await api("/start", { group: $("room").value });
    $("message").value = "";
    activeSender = null;
    status("群聊已开始。");
    await syncLive();
    $("message").focus();
  });
};
function typing(sender, active) {
  if (!session || !sender) return;
  const runId = session.id;
  enqueue(() => api("/typing", { run: runId, sender, active }));
}
$("message").oninput = () => {
  const sender = $("sender").value.trim();
  if (activeSender && (!$("message").value.trim() || activeSender !== sender)) {
    typing(activeSender, false);
    activeSender = null;
  }
  if (session && sender && $("message").value.trim() && !activeSender) {
    activeSender = sender;
    typing(sender, true);
  }
};
$("sender").onchange = () => {
  if (activeSender) {
    typing(activeSender, false);
    activeSender = null;
  }
};
$("compose").onsubmit = (e) => {
  e.preventDefault();
  if (!session) return;
  const payload = {
    run: session.id,
    sender: $("sender").value.trim(),
    text: $("message").value.trim(),
    replyTo: $("quote").value,
  };
  $("send").disabled = true;
  enqueue(async () => {
    try {
      await api("/send", payload);
      activeSender = null;
      $("message").value = "";
      $("quote").value = "";
      status("消息已送入原型。");
      await syncLive();
      $("message").focus();
    } finally {
      $("send").disabled = !session;
    }
  });
};
$("download").onclick = () => {
  if (session?.pack)
    downloadJson("group-chat-" + session.id + ".json", session.pack);
};
