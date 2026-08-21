/* RMTT 控制台前端逻辑 */
"use strict";

const $ = (id) => document.getElementById(id);
const clamp = (v, lo, hi) => Math.max(lo, Math.min(hi, v));

/* ================= WebSocket ================= */
let ws = null;
let wsTimer = null;
let droneConnected = false;

function wsSend(obj) {
  if (ws && ws.readyState === WebSocket.OPEN) {
    ws.send(JSON.stringify(obj));
    return true;
  }
  return false;
}

function connectWS() {
  clearTimeout(wsTimer);
  const proto = location.protocol === "https:" ? "wss" : "ws";
  ws = new WebSocket(proto + "://" + location.host + "/ws");
  ws.onopen = () => log("sys", "已连上本地服务 " + location.host);
  ws.onclose = () => {
    setConnPill(false);
    log("sys", "与本地服务断开，2s 后重连…");
    wsTimer = setTimeout(connectWS, 2000);
  };
  ws.onmessage = (e) => {
    let m; try { m = JSON.parse(e.data); } catch { return; }
    switch (m.type) {
      case "hello":
        setConnPill(m.connected);
        break;
      case "conn":
        setConnPill(m.connected);
        if (m.connected) {
          const i = m.info || {};
          log("ok", "✔ SDK 握手成功  sdk=" + (i["sdk?"] || i["command"] || "?")
            + "  SN=" + (i["sn?"] || "?") + "  电量=" + (i["battery?"] || "?"));
          refreshWifiCurrent();
        } else {
          log("err", "✘ 连接失败: " + JSON.stringify(m.info || {}));
        }
        break;
      case "connect_result":
        if (!m.ok && m.info && m.info.error) log("err", "连接错误: " + m.info.error);
        break;
      case "resp":
        logResp(m.cmd, m.resp);
        break;
      case "state":
        renderState(m);
        break;
    }
  };
}

/* ================= 顶部状态 ================= */
function setConnPill(on) {
  droneConnected = !!on;
  const pill = $("conn-pill");
  pill.textContent = on ? "已连接无人机" : "未连接无人机";
  pill.className = "pill " + (on ? "on" : "off");
  $("btn-connect").disabled = on;
  $("btn-connect").style.opacity = on ? .4 : 1;
}

async function refreshWifiCurrent() {
  try {
    const r = await fetch("/api/wifi/scan");
    const j = await r.json();
    const cur = j.current || "--";
    $("wifi-pill").textContent = "WiFi: " + cur;
    $("wifi-pill").className = "pill " + (/RMTT|TELLO/i.test(cur) ? "on" : "mid");
  } catch {}
}

/* ================= 日志 ================= */
function log(kind, text) {
  const box = $("cmd-log");
  const div = document.createElement("div");
  div.className = "log-line log-" + kind;
  const t = new Date().toTimeString().slice(0, 8);
  div.textContent = "[" + t + "] " + text;
  box.appendChild(div);
  box.scrollTop = box.scrollHeight;
}
function logResp(cmd, resp) {
  log("cmd", "> " + cmd);
  const bad = /error|<超时|</.test(resp) && !/^ok/i.test(resp);
  log(bad ? "err" : "ok", resp);
}

/* ================= 指令发送 ================= */
function sendCmd(cmd) {
  cmd = (cmd || "").trim();
  if (!cmd) return;
  if (!droneConnected && !/^command$/.test(cmd.toLowerCase())) {
    log("sys", "（未连接无人机，指令仍会尝试发送）");
  }
  wsSend({ type: "cmd", cmd });
}

/* ================= 遥测渲染 ================= */
let lastStateTs = 0;
function renderState(m) {
  const d = m.data || {};
  lastStateTs = m.ts || Date.now() / 1000;
  const set = (id, v, digits) => {
    const el = $(id);
    el.textContent = (v === undefined || v === null || isNaN(v)) ? "--"
      : (digits !== undefined ? Number(v).toFixed(digits) : String(Math.round(v)));
  };
  set("t-bat", d.bat);
  set("t-h", d.h);
  set("t-tof", d.tof);
  set("t-time", d.time);
  set("t-pitch", d.pitch, 1);
  set("t-roll", d.roll, 1);
  set("t-yaw", d.yaw, 1);
  set("t-baro", d.baro, 2);
  set("t-wifi", d.wifi !== undefined ? d.wifi : undefined);
  if (d.templ !== undefined && d.temph !== undefined) {
    $("t-temp").textContent = d.templ + "-" + Math.round(d.temph);
  } else set("t-temp", undefined);
  set("t-vg", d.vgx !== undefined ? Math.round(d.vgx) + "/" + Math.round(d.vgy || 0) + "/" + Math.round(d.vgz || 0) : undefined);
  set("t-ag", d.agx !== undefined ? Number(d.agx).toFixed(1) : undefined);

  // 电量条
  if (d.bat !== undefined) {
    const bar = $("bat-bar");
    const b = clamp(d.bat, 0, 100);
    bar.style.width = b + "%";
    bar.style.background = b > 50 ? "var(--accent)" : b > 20 ? "var(--warn)" : "var(--danger)";
  }
}

setInterval(() => {
  const age = lastStateTs ? (Date.now() / 1000 - lastStateTs) : null;
  $("state-age").textContent = age === null ? "无数据"
    : age < 1 ? "实时" : (age.toFixed(1) + "s 前");
}, 300);

/* 健康轮询: FPS + 视频/连接兜底显示 */
setInterval(async () => {
  try {
    const r = await fetch("/api/health");
    const j = await r.json();
    $("fps-badge").textContent = (j.video ? j.fps.toFixed(0) : "--") + " fps";
  } catch {}
  refreshWifiCurrent();
}, 3000);

/* ================= 摇杆 ================= */
const rc = { a: 0, b: 0, c: 0, d: 0 };          // 汇总输出
const stickVal = { l: { x: 0, y: 0 }, r: { x: 0, y: 0 } };
const keys = new Set();

function makeStick(el, which) {
  const knob = el.querySelector(".knob");
  let active = false;

  function setFromEvent(e) {
    const r = el.getBoundingClientRect();
    const cx = r.left + r.width / 2, cy = r.top + r.height / 2;
    const max = r.width / 2 - 26;
    let dx = clamp((e.clientX - cx) / max, -1, 1);
    let dy = clamp((e.clientY - cy) / max, -1, 1);
    stickVal[which] = { x: Math.round(dx * 100), y: Math.round(dy * 100) };
    knob.style.left = 50 + dx * (max / (r.width / 2) * 50) + "%";
    knob.style.top = 50 + dy * (max / (r.height / 2) * 50) + "%";
  }
  el.addEventListener("pointerdown", (e) => {
    active = true; el.setPointerCapture(e.pointerId);
    el.classList.add("active"); setFromEvent(e);
  });
  el.addEventListener("pointermove", (e) => { if (active) setFromEvent(e); });
  const end = () => {
    active = false; el.classList.remove("active");
    stickVal[which] = { x: 0, y: 0 };
    knob.style.left = "50%"; knob.style.top = "50%";
  };
  el.addEventListener("pointerup", end);
  el.addEventListener("pointercancel", end);
}
makeStick($("stick-l"), "l");
makeStick($("stick-r"), "r");

/* 键盘 */
const KEYMAP = {
  KeyW: "c+", KeyS: "c-", KeyA: "d-", KeyD: "d+",
  ArrowUp: "b+", ArrowDown: "b-", ArrowLeft: "a-", ArrowRight: "a+",
};
addEventListener("keydown", (e) => {
  if (e.target.tagName === "INPUT" || e.target.tagName === "SELECT") return;
  if (e.code === "Enter") { sendCmd("takeoff"); e.preventDefault(); return; }
  if (e.code === "Backspace") { sendCmd("land"); e.preventDefault(); return; }
  if (e.code === "KeyX") { armEmergency(); return; }
  if (e.code === "Space") { zeroAll(); e.preventDefault(); return; }
  const m = KEYMAP[e.code];
  if (m) { keys.add(m); e.preventDefault(); }
});
addEventListener("keyup", (e) => { const m = KEYMAP[e.code]; if (m) keys.delete(m); });

function computeRC() {
  let a = 0, b = 0, c = 0, d = 0;
  // 指针摇杆: 左摇杆 x->d(yaw) y->c(油门)  右摇杆 x->a(左右) y->b(前后)
  d += stickVal.l.x; c += -stickVal.l.y;
  a += stickVal.r.x; b += -stickVal.r.y;
  // 键盘叠加
  for (const k of keys) {
    const v = 60;
    if (k === "c+") c += v; if (k === "c-") c -= v;
    if (k === "d+") d += v; if (k === "d-") d -= v;
    if (k === "b+") b += v; if (k === "b-") b -= v;
    if (k === "a+") a += v; if (k === "a-") a -= v;
  }
  rc.a = clamp(a, -100, 100);
  rc.b = clamp(b, -100, 100);
  rc.c = clamp(c, -100, 100);
  rc.d = clamp(d, -100, 100);
}

function zeroAll() {
  keys.clear();
  stickVal.l = { x: 0, y: 0 }; stickVal.r = { x: 0, y: 0 };
  for (const id of ["stick-l", "stick-r"]) {
    const el = $(id);
    el.classList.remove("active");
    el.querySelector(".knob").style.left = "50%";
    el.querySelector(".knob").style.top = "50%";
  }
}

/* RC 限频发送: 有输入时 20Hz；刚归零时补发一帧 */
let rcActive = false, rcZeroSent = true;
setInterval(() => {
  computeRC();
  const nonzero = rc.a || rc.b || rc.c || rc.d;
  if (nonzero) {
    rcActive = true; rcZeroSent = false;
    wsSend({ type: "rc", a: rc.a, b: rc.b, c: rc.c, d: rc.d });
  } else if (rcActive && !rcZeroSent) {
    rcZeroSent = true; rcActive = false;
    wsSend({ type: "rc", a: 0, b: 0, c: 0, d: 0 });
  }
}, 50);

/* ================= 飞行按钮 ================= */
$("btn-takeoff").onclick = () => sendCmd("takeoff");
$("btn-land").onclick = () => sendCmd("land");

let emergencyArmed = 0;
function armEmergency() {
  const btn = $("btn-emergency");
  if (Date.now() - emergencyArmed < 1500) {
    sendCmd("emergency");
    log("err", "!! EMERGENCY 已发送");
    emergencyArmed = 0;
    btn.textContent = "✖ 急停";
  } else {
    emergencyArmed = Date.now();
    btn.textContent = "再按一次确认急停";
    setTimeout(() => {
      if (Date.now() - emergencyArmed >= 1400) { btn.textContent = "✖ 急停"; emergencyArmed = 0; }
    }, 1600);
  }
}
$("btn-emergency").onclick = armEmergency;

$("btn-speed-set").onclick = () => {
  const v = $("speed").value;
  $("speed-val").textContent = v;
  sendCmd("speed " + v);
};
$("speed").oninput = (e) => $("speed-val").textContent = e.target.value;

document.querySelectorAll(".flip").forEach((b) =>
  b.onclick = () => sendCmd("flip " + b.dataset.flip));
document.querySelectorAll("[data-cmd]").forEach((b) =>
  b.onclick = () => sendCmd(b.dataset.cmd));

/* ================= 图传 ================= */
let streaming = false;
function setStream(on) {
  const img = $("video"), ph = $("video-placeholder");
  if (on) {
    img.src = "/video.mjpg?ts=" + Date.now();
    img.hidden = false; ph.style.display = "none";
    streaming = true;
  } else {
    img.removeAttribute("src"); img.hidden = true; ph.style.display = "flex";
    ph.textContent = "图传已关闭";
    streaming = false;
  }
}
$("btn-streamon").onclick = () => sendCmd("streamon");
$("btn-streamoff").onclick = () => sendCmd("streamoff");
$("btn-snap").onclick = () => {
  const img = $("video");
  if (!streaming || !img.naturalWidth) { log("sys", "当前没有画面可截图"); return; }
  const cv = $("snap-canvas");
  cv.width = img.naturalWidth; cv.height = img.naturalHeight;
  cv.getContext("2d").drawImage(img, 0, 0);
  const a = document.createElement("a");
  a.href = cv.toDataURL("image/png");
  a.download = "rmtt-" + Date.now() + ".png";
  a.click();
  log("ok", "📸 截图已保存");
};

// streamon 成功回复后自动挂载 MJPEG
const origLogResp = logResp;
logResp = function (cmd, resp) {
  origLogResp(cmd, resp);
  const low = cmd.toLowerCase();
  if (low === "streamon" && /^ok/i.test(resp)) setStream(true);
  if (low === "streamoff" && /^ok/i.test(resp)) setStream(false);
};

/* ================= 命令控制台 ================= */
const cmdHistory = [];
let histIdx = -1;
$("cmd-form").onsubmit = (e) => {
  e.preventDefault();
  const inp = $("cmd-input");
  const v = inp.value.trim();
  if (!v) return;
  sendCmd(v);
  cmdHistory.push(v);
  if (cmdHistory.length > 100) cmdHistory.shift();
  histIdx = cmdHistory.length;
  inp.value = "";
};
$("cmd-input").addEventListener("keydown", (e) => {
  if (e.key === "ArrowUp") {
    if (histIdx > 0) { histIdx--; $("cmd-input").value = cmdHistory[histIdx]; }
    e.preventDefault();
  } else if (e.key === "ArrowDown") {
    if (histIdx < cmdHistory.length - 1) { histIdx++; $("cmd-input").value = cmdHistory[histIdx]; }
    else { histIdx = cmdHistory.length; $("cmd-input").value = ""; }
    e.preventDefault();
  }
});

/* ================= 连接按钮 ================= */
$("btn-connect").onclick = () => {
  log("sys", "正在连接 192.168.10.1 (UDP 8889) …");
  wsSend({ type: "connect" });
};
$("btn-disconnect").onclick = () => {
  wsSend({ type: "disconnect" });
  log("sys", "已断开（急停保护已执行）");
};

/* ================= RMTT: LED ================= */
$("btn-led-send").onclick = () => {
  const mode = $("led-mode").value;
  const hex = $("led-color").value;
  const r = parseInt(hex.slice(1, 3), 16),
        g = parseInt(hex.slice(3, 5), 16),
        b = parseInt(hex.slice(5, 7), 16);
  sendCmd("EXT led " + mode + " " + r + " " + g + " " + b);
};

/* ================= RMTT: 点阵 ================= */
$("btn-mled-scroll").onclick = () => {
  const t = $("mled-text").value.trim();
  if (t) sendCmd("EXT mled s " + t);
};
$("btn-mled-static").onclick = () => {
  const t = $("mled-text").value.trim();
  if (t) sendCmd("EXT mled sl " + t);
};
$("btn-mled-preset").onclick = () => {
  const p = $("mled-preset").value;
  if (p !== "") sendCmd("EXT mled p " + p);
};
$("btn-mled-clear").onclick = () => sendCmd("EXT mled c");

/* 8x8 像素绘制器 */
const painter = $("pixel-painter");
const pxState = Array.from({ length: 8 }, () => Array(8).fill(false));
for (let y = 0; y < 8; y++) {
  for (let x = 0; x < 8; x++) {
    const cell = document.createElement("div");
    cell.className = "px";
    cell.dataset.x = x; cell.dataset.y = y;
    cell.onclick = () => {
      pxState[y][x] = !pxState[y][x];
      cell.classList.toggle("on", pxState[y][x]);
    };
    painter.appendChild(cell);
  }
}
$("btn-pixels-send").onclick = () => {
  sendCmd("EXT mled c");
  let n = 0;
  for (let y = 0; y < 8; y++)
    for (let x = 0; x < 8; x++)
      if (pxState[y][x]) {
        sendCmd("EXT mled g " + x + " " + y + " on");
        n++;
      }
  log("sys", "已下发点阵绘制 " + n + " 个像素");
};
$("btn-pixels-clear").onclick = () => {
  for (let y = 0; y < 8; y++)
    for (let x = 0; x < 8; x++) {
      pxState[y][x] = false;
      painter.children[y * 8 + x].classList.remove("on");
    }
};

/* ================= WiFi 管理 ================= */
$("btn-wifi-scan").onclick = async () => {
  const list = $("wifi-list");
  list.innerHTML = "<li class='sys'>扫描中…</li>";
  try {
    const r = await fetch("/api/wifi/scan");
    const j = await r.json();
    list.innerHTML = "";
    $("wifi-current").textContent = "当前: " + (j.current || "--");
    if (!j.ssids.length) { list.innerHTML = "<li>未扫描到网络（确认电脑有无线网卡）</li>"; return; }
    for (const s of j.ssids) {
      const li = document.createElement("li");
      const isDrone = j.drone_ssids.includes(s);
      if (isDrone) li.className = "drone";
      li.innerHTML = "<span>" + s + "</span>";
      const btn = document.createElement("button");
      btn.className = "btn small" + (isDrone ? " primary" : " ghost");
      btn.textContent = "连接";
      btn.onclick = async () => {
        btn.textContent = "连接中…";
        const rr = await fetch("/api/wifi/connect", {
          method: "POST", headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ ssid: s }),
        });
        const jj = await rr.json();
        log(jj.ok ? "ok" : "err", "WiFi: " + jj.msg);
        btn.textContent = "连接";
        setTimeout(refreshWifiCurrent, 4000);
      };
      li.appendChild(btn);
      list.appendChild(li);
    }
  } catch (err) {
    list.innerHTML = "<li>扫描失败: " + err + "</li>";
  }
};

async function setDroneWifi(mode) {
  const ssid = $("ap-ssid").value.trim();
  const pass = $("ap-pass").value.trim();
  if (!ssid || pass.length < 8) { log("err", "需要 SSID 且密码至少 8 位"); return; }
  sendCmd(mode + " " + ssid + " " + pass);
  log("sys", "已发送，无人机会重启热点，请稍后用新名称重连");
}
$("btn-ap-set").onclick = () => setDroneWifi("ap");
$("btn-wifi-set").onclick = () => setDroneWifi("wifi");

/* ================= 标签页 ================= */
document.querySelectorAll(".tab").forEach((t) => {
  t.onclick = () => {
    document.querySelectorAll(".tab").forEach((x) => x.classList.remove("active"));
    document.querySelectorAll(".tab-body").forEach((x) => x.classList.remove("active"));
    t.classList.add("active");
    $("tab-" + t.dataset.tab).classList.add("active");
  };
});

/* ================= 启动 ================= */
connectWS();
refreshWifiCurrent();
log("sys", "RMTT 控制台就绪。请先在「WiFi 管理」连接 RMTT-xxx 热点，再点「连接无人机」。");
