/* RMTT 控制台前端逻辑 */
"use strict";

const $ = (id) => document.getElementById(id);
const clamp = (v, lo, hi) => Math.max(lo, Math.min(hi, v));

/* ================= WebSocket ================= */
let ws = null;
let wsTimer = null;
let droneConnected = false;
let localService = "pending";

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
  ws.onopen = () => {
    localService = "ready";
    syncControls();
    log("sys", "已连上本地服务");
  };
  ws.onclose = () => {
    localService = "lost";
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
            + "  电量=" + (i["battery?"] || "?"));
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
  if(!on){zeroAll();setStream(false);renderState({data:{}});$("state-age").textContent="无数据";}
  syncControls();
}

const requireDrone = ["btn-disconnect","btn-takeoff","btn-land","btn-emergency","btn-speed-set",
 "btn-led-send","btn-mled-scroll","btn-mled-static","btn-mled-preset","btn-mled-clear",
 "btn-pixels-send","btn-ap-set","btn-wifi-set"];

function syncControls() {
  const ready=localService==="ready", connected=ready && droneConnected;
  $("service-notice").hidden=ready;
  $("service-notice").textContent=localService==="lost" ? "与本地服务的连接已丢失，正在自动重连；操控暂不可用。" : "正在连接本地服务…";
  $("service-notice").classList.toggle("error",localService==="lost");
  $("btn-connect").disabled=!ready || connected;
  $("btn-wifi-scan").disabled=!ready;
  $("cmd-form").querySelector("button").disabled=!connected;
  requireDrone.forEach(id => $(id).disabled=!connected);
  document.querySelectorAll(".flip,[data-cmd]").forEach(v => v.disabled=!connected);
  $("btn-streamon").disabled=!connected || streaming;
  $("btn-streamoff").disabled=!connected || !streaming;
  $("btn-snap").disabled=!connected || !streaming || !$("video").naturalWidth;
  $("video-placeholder").classList.toggle("error",localService==="lost");
  $("video-placeholder").querySelector("strong").textContent=localService==="lost" ? "本地连接丢失" : (streaming ? "等待图传" : "无信号");
  $("video-placeholder").querySelector("span:last-child").textContent=streaming ? "正在等待画面数据" : "先连接无人机，再开启图传";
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
  log("cmd", /^\s*(ap|wifi)\s+\S/i.test(cmd) ? "> [网络凭据已隐藏]" : "> " + cmd);
  const bad = /error|<超时|</.test(resp) && !/^ok/i.test(resp);
  log(bad ? "err" : "ok", resp);
}

/* ================= 指令发送 ================= */
function sendCmd(cmd) {
  cmd = (cmd || "").trim();
  if (!cmd) return;
  if (!droneConnected && !/^command$/.test(cmd.toLowerCase())) {
    log("sys", "未连接无人机，未发送指令");
    return false;
  }
  if(!wsSend({type:"cmd",cmd})){log("err","本地服务不可用，未发送");return false;}
  return true;
}

/* ================= 遥测渲染 ================= */
let lastStateTs = 0;
function renderState(m) {
  const d = m.data || {};
  lastStateTs = Object.keys(d).length ? (m.ts || Date.now()/1000) : 0;
  const set = (id, v, digits) => {
    const el = $(id);
    el.textContent = (v === undefined || v === null || isNaN(v)) ? "--"
      : (digits !== undefined ? Number(v).toFixed(digits) : String(Math.round(v)));
  };
  $("t-bat").textContent=d.bat===undefined ? "--%" : Math.round(clamp(Number(d.bat),0,100))+"%";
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
  $("t-vg").textContent=d.vgx===undefined ? "--" : [d.vgx,d.vgy,d.vgz].map(n => Math.round(Number(n)||0)).join("/");
  set("t-ag", d.agx !== undefined ? Number(d.agx).toFixed(1) : undefined);

  // 电量条
  const bar = $("bat-bar");
  if (d.bat !== undefined) {
    const b = clamp(d.bat, 0, 100);
    bar.style.width = b + "%";
    bar.style.background = b > 50 ? "var(--teal)" : b > 20 ? "var(--warn)" : "var(--danger)";
  } else bar.style.width="0";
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
    if(!droneConnected || localService!=="ready")return;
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
  el.addEventListener("lostpointercapture", end);
}
makeStick($("stick-l"), "l");
makeStick($("stick-r"), "r");

/* 键盘 */
const KEYMAP = {
  KeyW: "c+", KeyS: "c-", KeyA: "d-", KeyD: "d+",
  ArrowUp: "b+", ArrowDown: "b-", ArrowLeft: "a-", ArrowRight: "a+",
};
addEventListener("keydown", (e) => {
  if(!droneConnected || localService!=="ready" || e.repeat || e.defaultPrevented
      || e.target.closest("input,select,button,textarea,a,[contenteditable]"))return;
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

addEventListener("blur",zeroAll);
document.addEventListener("visibilitychange",() => {if(document.hidden)zeroAll();});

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
  if(!droneConnected || localService!=="ready"){rcActive=false;rcZeroSent=true;return;}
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
  if(!droneConnected || localService!=="ready")return;
  if (Date.now() - emergencyArmed < 1500) {
    if(sendCmd("emergency"))log("err","紧急停止指令已送出；请确认飞行器状态");
    emergencyArmed = 0;
    btn.textContent = "急停";
  } else {
    emergencyArmed = Date.now();
    btn.textContent = "再按一次确认急停";
    setTimeout(() => {
      if (Date.now() - emergencyArmed >= 1400) { btn.textContent = "急停"; emergencyArmed = 0; }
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
  b.onclick = () => {
    if(b.dataset.cmd==="reboot" && !confirm("重启会结束当前连接，只应在飞行器已降落时使用。继续？"))return;
    sendCmd(b.dataset.cmd);
  });

/* ================= 图传 ================= */
let streaming = false;
function setStream(on) {
  const img = $("video"), ph = $("video-placeholder");
  if (on) {
    img.src = "/video.mjpg?ts=" + Date.now();
    img.hidden = false; ph.hidden = false;
    streaming = true;
  } else {
    img.removeAttribute("src"); img.hidden = true; ph.hidden = false;
    streaming = false;
  }
  syncControls();
}
$("video").addEventListener("load",() => {
  if(streaming){$("video-placeholder").hidden=true;syncControls();}
});
$("video").addEventListener("error",() => {
  if(streaming){$("video-placeholder").hidden=false;syncControls();}
});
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
  if(!sendCmd(v))return;
  if(!/^\s*(ap|wifi)\s+\S/i.test(v))cmdHistory.push(v);
  if (cmdHistory.length > 100) cmdHistory.shift();
  histIdx = cmdHistory.length;
  inp.value = "";
};
$("btn-log-clear").onclick=() => $("cmd-log").replaceChildren();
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
  if(wsSend({type:"disconnect"}))log("sys","已请求断开，等待状态确认");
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
    const cell = document.createElement("button");
    cell.type="button";cell.className="px";
    cell.setAttribute("aria-label","第 "+(y+1)+" 行，第 "+(x+1)+" 列");
    cell.setAttribute("aria-pressed","false");
    cell.dataset.x = x; cell.dataset.y = y;
    cell.onclick = () => {
      pxState[y][x] = !pxState[y][x];
      cell.classList.toggle("on",pxState[y][x]);
      cell.setAttribute("aria-pressed",String(pxState[y][x]));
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
      painter.children[y*8+x].classList.remove("on");
      painter.children[y*8+x].setAttribute("aria-pressed","false");
    }
};

/* ================= WiFi 管理 ================= */
$("btn-wifi-scan").onclick=async () => {
  const list=$("wifi-list"), scan=$("btn-wifi-scan");
  const note=(message) => {
    const li=document.createElement("li");li.textContent=message;list.replaceChildren(li);
  };
  scan.disabled=true;note("正在扫描网络…");
  try {
    const result=await fetch("/api/wifi/scan");
    if(!result.ok)throw Error("scan");
    const model=await result.json();
    const names=Array.isArray(model.ssids) ? model.ssids : [];
    const drones=Array.isArray(model.drone_ssids) ? model.drone_ssids : [];
    $("wifi-current").textContent="当前："+(model.current || "未连接");
    if(names.length===0){note("未扫描到网络");return;}
    list.replaceChildren();
    for(const name of names) {
      const li=document.createElement("li");
      const isDrone=drones.includes(name), isCurrent=name===model.current;
      const label=document.createElement("span");label.textContent=name;
      li.classList.toggle("drone",isDrone);li.appendChild(label);
      const button=document.createElement("button");
      button.type="button";button.className="btn small";
      button.textContent=isCurrent ? "已连接" : (isDrone ? "连接" : "非设备网络");
      button.disabled=!isDrone || isCurrent;
      button.setAttribute("aria-label",button.textContent+" "+name);
      button.onclick=async () => {
        button.disabled=true;button.textContent="连接中…";
        try {
          const r=await fetch("/api/wifi/connect",{method:"POST",headers:{"Content-Type":"application/json"},body:JSON.stringify({ssid:name})});
          const outcome=await r.json();
          if(!r.ok || !outcome.ok)throw Error("connect");
          log("ok",outcome.msg || "系统已接受连接请求，等待确认");
          button.textContent="刷新状态";
          button.setAttribute("aria-label","刷新状态 "+name);
          await refreshWifiCurrent();
        } catch {
          log("err","无法连接设备网络；请使用系统 Wi-Fi 设置");
          button.textContent="重试";
          button.setAttribute("aria-label","重试 "+name);
        } finally { button.disabled=false; }
      };
      li.appendChild(button);list.appendChild(li);
    }
  } catch {note("扫描失败；检查本地服务和无线网卡后重试。");}
  finally {scan.disabled=localService!=="ready";}
};

async function setDroneWifi(mode) {
  const ssid = $("ap-ssid").value.trim();
  const input=$("ap-pass"), pass=input.value;
  if(!ssid || /\s/.test(ssid) || /\s/.test(pass) || pass.length<8){
    input.setCustomValidity("请输入至少 8 位、不含空格的密码和不含空格的网络名");
    input.reportValidity();return;
  }
  input.setCustomValidity("");
  if(!confirm("修改设备网络会断开连接。确认继续？"))return;
  if(sendCmd(mode+" "+ssid+" "+pass)){
    input.value="";
    log("sys","已提交网络修改请求，等待设备应答");
  }
}
$("ap-pass").addEventListener("input",e => e.target.setCustomValidity(""));
$("btn-ap-set").onclick = () => setDroneWifi("ap");
$("btn-wifi-set").onclick = () => setDroneWifi("wifi");

/* ================= 标签页 ================= */
const tabs=Array.from(document.querySelectorAll(".tab"));
function switchTab(tab) {
  for(const t of tabs) {
    const active=t===tab;
    t.classList.toggle("active",active);t.tabIndex=active?0:-1;
    t.setAttribute("aria-selected",String(active));
    $("tab-"+t.dataset.tab).classList.toggle("active",active);
  }
}
for(const t of tabs){
  t.onclick=() => switchTab(t);
  t.addEventListener("keydown",e => {
    const i=tabs.indexOf(t);
    let x=e.key==="ArrowLeft"?(i+tabs.length-1)%tabs.length:e.key==="ArrowRight"?(i+1)%tabs.length:e.key==="Home"?0:e.key==="End"?tabs.length-1:-1;
    if(x>=0){e.preventDefault();switchTab(tabs[x]);tabs[x].focus();}
  });
}

/* ================= 启动 ================= */
syncControls();
connectWS();
refreshWifiCurrent();
log("sys", "RMTT 控制台就绪。请先在「WiFi 管理」连接 RMTT-xxx 热点，再点「连接无人机」。");
