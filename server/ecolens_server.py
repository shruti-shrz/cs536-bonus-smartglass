"""EcoLens laptop server.

Glasses POST camera frames to /frame and get the latest detections back in the response.
- YOLO-World tracks objects on every frame (live circles, quick category from a lookup table).
- Gemini names each newly tracked object once (exact label + sub-part categories); results are cached per track.
The phone opens http://<laptop-ip>:5000/ to watch the live view with circles and categories.
"""
import base64
import json
import os
import socket
import sys
import threading
import time
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import cv2
import numpy as np
from ultralytics import YOLO

PORT = 5000
KEY_FILE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "gemini_key.txt")   # git-ignored


def read_api_key():
    key = os.environ.get("GEMINI_API_KEY", "").strip()
    if not key and os.path.exists(KEY_FILE):
        with open(KEY_FILE, encoding="utf-8") as f:
            key = f.read().strip()
    if not key:
        sys.exit("No Gemini API key: put it in server/gemini_key.txt or set GEMINI_API_KEY.")
    return key


API_KEY = read_api_key()
YOLO_WEIGHTS = "yolov8s-worldv2.pt"
SETTINGS_FILE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "settings.json")
MODELS = {"full": "gemini-3.5-flash", "lite": "gemini-3.5-flash-lite"}
DEFAULT_SETTINGS = {"max_items": 5, "model": "full", "subparts": True}
MODES = ("running", "paused", "stopped")
MAX_ITEMS_LIMIT = 6
CONF = 0.05             # low on purpose: the tracker uses weak detections to keep existing objects alive
TRACKER_CFG = os.path.join(os.path.dirname(os.path.abspath(__file__)), "ecolens_tracker.yaml")
HANDOFF_SECONDS = 1.0   # a new box in the same spot as an object seen this recently is that object
MIN_SEEN_BEFORE_GEMINI = 1
SKIP_IF_UNSEEN_SECONDS = 1.5
CROP_MAX_SIDE = 512
TRACK_FORGET_SECONDS = 60
CATEGORIES = {"RECYCLABLE", "COMPOSTABLE", "GENERAL WASTE", "E-WASTE", "HAZARDOUS"}

# YOLO-World vocabulary -> quick category shown until Gemini answers
VOCAB = {
    "bottle": "RECYCLABLE", "can": "RECYCLABLE", "jar": "RECYCLABLE", "thermos": "RECYCLABLE",
    "cardboard box": "RECYCLABLE", "paper": "RECYCLABLE", "book": "RECYCLABLE", "notebook": "RECYCLABLE",
    "newspaper": "RECYCLABLE", "cup": "RECYCLABLE", "food container": "RECYCLABLE", "carton": "RECYCLABLE",
    "plastic bag": "GENERAL WASTE", "food wrapper": "GENERAL WASTE", "chip bag": "GENERAL WASTE",
    "straw": "GENERAL WASTE", "tissue": "GENERAL WASTE", "styrofoam": "GENERAL WASTE",
    "shoe": "GENERAL WASTE", "clothing": "GENERAL WASTE", "toy": "GENERAL WASTE", "pen": "GENERAL WASTE",
    "fruit": "COMPOSTABLE", "banana": "COMPOSTABLE", "apple": "COMPOSTABLE", "food": "COMPOSTABLE",
    "plant": "COMPOSTABLE", "pinecone": "COMPOSTABLE",
    "cell phone": "E-WASTE", "laptop": "E-WASTE", "keyboard": "E-WASTE", "computer mouse": "E-WASTE",
    "headphones": "E-WASTE", "charger": "E-WASTE", "cable": "E-WASTE", "remote control": "E-WASTE",
    "battery": "HAZARDOUS", "spray can": "HAZARDOUS", "medicine bottle": "HAZARDOUS", "light bulb": "HAZARDOUS",
    # common classroom items
    "water bottle": "RECYCLABLE", "soda can": "RECYCLABLE", "juice box": "RECYCLABLE", "milk carton": "RECYCLABLE",
    "coffee cup": "COMPOSTABLE", "paper cup": "COMPOSTABLE", "plastic cup": "RECYCLABLE", "mug": "GENERAL WASTE",
    "paper bag": "RECYCLABLE", "envelope": "RECYCLABLE", "folder": "RECYCLABLE", "sticky notes": "RECYCLABLE",
    "magazine": "RECYCLABLE", "tissue box": "RECYCLABLE", "aluminum foil": "RECYCLABLE",
    "plastic container": "RECYCLABLE", "takeout box": "GENERAL WASTE", "styrofoam cup": "GENERAL WASTE",
    "candy wrapper": "GENERAL WASTE", "chocolate bar": "GENERAL WASTE", "granola bar": "GENERAL WASTE",
    "napkin": "COMPOSTABLE", "paper towel": "COMPOSTABLE", "plastic fork": "GENERAL WASTE",
    "plastic spoon": "GENERAL WASTE", "pencil": "GENERAL WASTE", "marker": "GENERAL WASTE",
    "eraser": "GENERAL WASTE", "scissors": "GENERAL WASTE", "stapler": "GENERAL WASTE", "tape": "GENERAL WASTE",
    "binder": "GENERAL WASTE", "backpack": "GENERAL WASTE", "bag": "GENERAL WASTE", "handbag": "GENERAL WASTE",
    "suitcase": "GENERAL WASTE", "umbrella": "GENERAL WASTE", "hat": "GENERAL WASTE", "jacket": "GENERAL WASTE",
    "glove": "GENERAL WASTE", "wallet": "GENERAL WASTE", "sandwich": "COMPOSTABLE", "orange": "COMPOSTABLE",
    "banana peel": "COMPOSTABLE", "apple core": "COMPOSTABLE", "orange peel": "COMPOSTABLE",
    "tablet": "E-WASTE", "calculator": "E-WASTE", "earbuds": "E-WASTE", "smartwatch": "E-WASTE",
    "power bank": "E-WASTE", "usb drive": "E-WASTE", "monitor": "E-WASTE",
}
CLASSES = list(VOCAB)

OBJECT_PROMPT = """You are EcoLens, a waste-sorting assistant. This image is a crop around ONE object seen through
smart glasses. Identify the LARGEST object in the crop. Anything inside it (its contents) counts as one of its
parts, but ignore separate objects that only lie on top of it or in front of it. Look closely at the material.

Return JSON only: {{"label": "...", "parts": [{{"name": "...", "category": "..."}}]}}
- "label": short specific name, e.g. "Plastic water bottle", "Peanuts in plastic jar", "Metal thermos".
- category must be exactly one of RECYCLABLE, COMPOSTABLE, GENERAL WASTE, E-WASTE, HAZARDOUS.
- Use ONE part when the whole object goes in one bin.
- Use SEVERAL parts only when components or contents go to different bins, for example:
    peanuts in a plastic jar -> [{{"name":"Plastic jar","category":"RECYCLABLE"}},{{"name":"Peanuts","category":"COMPOSTABLE"}}]
    takeaway coffee cup -> [{{"name":"Paper cup","category":"COMPOSTABLE"}},{{"name":"Plastic lid","category":"RECYCLABLE"}}]
    laptop -> [{{"name":"Laptop","category":"E-WASTE"}},{{"name":"Battery","category":"HAZARDOUS"}}]
- Categorize accurately: clean glass, metal, rigid plastic, paper and cardboard are RECYCLABLE; food and plant matter
  is COMPOSTABLE; electronics and cables are E-WASTE; batteries, chemicals, paint and medicine are HAZARDOUS; only
  items that truly cannot be recycled or composted (chip bags, styrofoam, used tissues, ceramics) are GENERAL WASTE.
- If the crop does not show a disposable object (a person, hand, wall, floor, door, furniture), return {{"label": null}}."""

cond = threading.Condition()
frame = {"jpeg": None, "id": 0, "time": 0.0}
result_lock = threading.Lock()
result = {"items": [], "updated": 0.0, "yolo_fps": 0.0, "error": ""}

tracks_lock = threading.Lock()
tracks = {}          # track id -> {"seen": n, "last": t, "info": None | {...} | "ignore", "asked": bool, "wait_for": id}
gemini_pool = ThreadPoolExecutor(max_workers=MAX_ITEMS_LIMIT)
gemini_error = {"msg": ""}
control = {"mode": "running", "reset": False}


def log(msg):
    print(time.strftime("%H:%M:%S"), msg, flush=True)


def clean_settings(raw, base):
    s = dict(base)
    if "max_items" in raw:
        s["max_items"] = max(1, min(MAX_ITEMS_LIMIT, int(raw["max_items"])))
    if raw.get("model") in MODELS:
        s["model"] = raw["model"]
    if "subparts" in raw:
        s["subparts"] = bool(raw["subparts"])
    return s


def load_settings():
    try:
        with open(SETTINGS_FILE, encoding="utf-8") as f:
            return clean_settings(json.load(f), DEFAULT_SETTINGS)
    except (OSError, ValueError):
        return dict(DEFAULT_SETTINGS)


def save_settings(s):
    with open(SETTINGS_FILE, "w", encoding="utf-8") as f:
        json.dump(s, f, indent=2)


settings = load_settings()


def norm_category(c):
    c = str(c or "").upper().replace("_", " ").strip()
    if c in CATEGORIES:
        return c
    if c.startswith("GENERAL") or c in ("TRASH", "LANDFILL"):
        return "GENERAL WASTE"
    if "COMPOST" in c:
        return "COMPOSTABLE"
    if "RECYCL" in c:
        return "RECYCLABLE"
    if "E-WASTE" in c or "EWASTE" in c or "ELECTRON" in c:
        return "E-WASTE"
    if "HAZARD" in c:
        return "HAZARDOUS"
    return "GENERAL WASTE"


# ── Gemini: name one object ──────────────────────────────────────────────────

def call_gemini(prompt, jpeg):
    body = {
        "contents": [{"parts": [
            {"text": prompt},
            {"inline_data": {"mime_type": "image/jpeg", "data": base64.b64encode(jpeg).decode()}},
        ]}],
        "generationConfig": {"responseMimeType": "application/json", "temperature": 0.2},
    }
    url = f"https://generativelanguage.googleapis.com/v1beta/models/{MODELS[settings['model']]}:generateContent"
    req = urllib.request.Request(
        url, data=json.dumps(body).encode(),
        headers={"Content-Type": "application/json", "x-goog-api-key": API_KEY})
    with urllib.request.urlopen(req, timeout=10) as r:
        resp = json.load(r)
    parts = resp["candidates"][0]["content"]["parts"]
    return "".join(p.get("text", "") for p in parts if not p.get("thought"))


def identify(track_id, crop_jpeg, guess):
    # Queued requests for objects that already left the view would only delay the ones still in it.
    with tracks_lock:
        t = tracks.get(track_id)
        if t is None or time.time() - t.get("last", 0) > SKIP_IF_UNSEEN_SECONDS:
            if t is not None:
                t["asked"] = False
            return
    t0 = time.time()
    info = None
    try:
        text = call_gemini(OBJECT_PROMPT.format(), crop_jpeg)
        data = json.loads(text[text.find("{"):text.rfind("}") + 1])
        label = data.get("label")
        if not label:
            info = "ignore"
        else:
            label = str(label).strip()
            parts = [{"name": str(p.get("name") or label).strip(), "category": norm_category(p.get("category"))}
                     for p in (data.get("parts") or []) if isinstance(p, dict)]
            info = {"label": label, "parts": parts or [{"name": label, "category": VOCAB.get(guess, "GENERAL WASTE")}]}
        gemini_error["msg"] = ""
        desc = "not waste" if info == "ignore" else \
            info["label"] + " [" + ", ".join(f"{p['name']}={p['category']}" for p in info["parts"]) + "]"
        log(f"Gemini #{track_id} ({guess}) {int((time.time() - t0) * 1000)} ms -> {desc}")
    except urllib.error.HTTPError as e:
        msg = {402: "Gemini: no credit", 429: "Gemini: quota hit"}.get(e.code, f"Gemini HTTP {e.code}")
        gemini_error["msg"] = msg
        log(f"{msg}: {e.read()[:160]!r}")
    except Exception as e:
        gemini_error["msg"] = "Gemini error"
        log(f"Gemini #{track_id} error: {e!r}")
    with tracks_lock:
        t = tracks.get(track_id)
        if t is not None:
            if info is not None:
                t["info"] = info
            else:
                t["asked"] = False      # failed: allow a retry later
                t["retry_at"] = time.time() + 2


def main_category(parts):
    """With sub-parts turned off, an object shows the bin of its most restrictive part."""
    cats = {p["category"] for p in parts}
    for c in ("HAZARDOUS", "E-WASTE", "GENERAL WASTE", "RECYCLABLE", "COMPOSTABLE"):
        if c in cats:
            return c
    return "GENERAL WASTE"


def iou(a, b):
    ix = max(0.0, min(a[2], b[2]) - max(a[0], b[0]))
    iy = max(0.0, min(a[3], b[3]) - max(a[1], b[1]))
    inter = ix * iy
    union = (a[2] - a[0]) * (a[3] - a[1]) + (b[2] - b[0]) * (b[3] - b[1]) - inter
    return inter / union if union > 0 else 0.0


def new_track(box, now):
    """YOLO sometimes drops an object and re-adds it under a new id. If the new box sits where an object
    was less than a second ago, treat it as that object instead of asking Gemini again."""
    t = {"seen": 0, "info": None, "asked": False, "retry_at": 0, "wait_for": None}
    best_tid, best_iou = None, 0.5
    for tid, v in tracks.items():
        if now - v.get("last", 0) < HANDOFF_SECONDS and "box" in v and (v["info"] is not None or v["asked"]):
            o = iou(v["box"], box)
            if o > best_iou:
                best_tid, best_iou = tid, o
    if best_tid is not None:
        v = tracks[best_tid]
        if v["info"] is not None:
            t["info"] = v["info"]
        else:
            t["wait_for"] = best_tid    # its Gemini answer is on the way; share it instead of asking again
    return t


def crop_jpeg(img, box):
    h, w = img.shape[:2]
    x1, y1, x2, y2 = box
    px, py = (x2 - x1) * 0.15, (y2 - y1) * 0.15
    x1, y1 = int(max(0, x1 - px)), int(max(0, y1 - py))
    x2, y2 = int(min(w, x2 + px)), int(min(h, y2 + py))
    crop = img[y1:y2, x1:x2]
    scale = CROP_MAX_SIDE / max(crop.shape[:2])
    if scale < 1:
        crop = cv2.resize(crop, None, fx=scale, fy=scale, interpolation=cv2.INTER_AREA)
    ok, buf = cv2.imencode(".jpg", crop, [cv2.IMWRITE_JPEG_QUALITY, 85])
    return buf.tobytes() if ok else None


# ── YOLO: live tracking on every frame ───────────────────────────────────────

def detector_worker():
    model = YOLO(YOLO_WEIGHTS)
    model.set_classes(CLASSES)
    log(f"YOLO-World ready ({len(CLASSES)} classes)")
    last_id, n, t_fps = 0, 0, time.time()
    while True:
        with cond:
            cond.wait_for(lambda: frame["id"] != last_id or control["reset"], timeout=1)
            is_new = frame["id"] != last_id
            jpeg, last_id = frame["jpeg"], frame["id"]
        if control["reset"]:
            control["reset"] = False
            with tracks_lock:
                tracks.clear()
            try:
                model.predictor.trackers[0].reset()
            except (AttributeError, IndexError, TypeError):
                pass    # tracker not created yet
        if control["mode"] != "running" or not is_new:
            with result_lock:
                result["items"] = []
                result["updated"] = time.time()
            continue
        img = cv2.imdecode(np.frombuffer(jpeg, np.uint8), cv2.IMREAD_COLOR)
        if img is None:
            continue
        h, w = img.shape[:2]
        try:
            r = model.track(img, persist=True, conf=CONF, imgsz=640, agnostic_nms=True,
                            tracker=TRACKER_CFG, verbose=False)[0]
        except Exception as e:
            log(f"YOLO error: {e!r}")
            continue

        now = time.time()
        dets = []
        if r.boxes is not None and r.boxes.id is not None:
            for xyxy, cls, conf, tid in zip(r.boxes.xyxy.tolist(), r.boxes.cls.tolist(),
                                            r.boxes.conf.tolist(), r.boxes.id.tolist()):
                x1, y1, x2, y2 = xyxy
                area = (x2 - x1) * (y2 - y1) / (w * h)
                if area > 0.6:          # whole-scene boxes are background, not objects
                    continue
                dets.append((area * conf, int(tid), CLASSES[int(cls)], xyxy))
        dets.sort(reverse=True)

        items = []
        with tracks_lock:
            for _, tid, guess, xyxy in dets:
                x1, y1, x2, y2 = xyxy
                box = [x1 / w, y1 / h, x2 / w, y2 / h]
                t = tracks.get(tid)
                if t is None:
                    t = tracks[tid] = new_track(box, now)
                t["seen"] += 1
                t["last"] = now
                t["box"] = box
                if t["info"] is None and t["wait_for"] is not None:
                    src = tracks.get(t["wait_for"])
                    if src is not None and src["info"] is not None:
                        t["info"] = src["info"]
                    elif src is None or not src["asked"]:
                        t["wait_for"] = None    # that request failed or was dropped: ask for this one ourselves
                if t["info"] == "ignore":
                    continue
                if len(items) >= settings["max_items"]:
                    continue
                if (t["info"] is None and t["wait_for"] is None and not t["asked"]
                        and t["seen"] >= MIN_SEEN_BEFORE_GEMINI and now >= t["retry_at"]):
                    c = crop_jpeg(img, xyxy)
                    if c:
                        t["asked"] = True
                        gemini_pool.submit(identify, tid, c, guess)
                info = t["info"]
                if info is None:
                    parts = [{"name": "...", "category": "SCANNING"}]
                elif settings["subparts"]:
                    parts = info["parts"]
                else:
                    parts = [{"name": info["label"], "category": main_category(info["parts"])}]
                items.append({
                    "id": tid,
                    "label": info["label"] if info else "Identifying...",
                    "parts": parts,
                    "pending": info is None,
                    "box": box,
                })
            for tid in [k for k, v in tracks.items() if now - v.get("last", now) > TRACK_FORGET_SECONDS]:
                del tracks[tid]

        n += 1
        fps = None
        if now - t_fps >= 2:
            fps = n / (now - t_fps)
            n, t_fps = 0, now
        with result_lock:
            result["items"] = items
            result["updated"] = now
            result["error"] = gemini_error["msg"]
            if fps is not None:
                result["yolo_fps"] = round(fps, 1)


def snapshot():
    with result_lock:
        d = dict(result)
    d["age"] = round(time.time() - d["updated"], 2) if d["updated"] else None
    d["latency_ms"] = int(1000 / d["yolo_fps"]) if d["yolo_fps"] else 0
    d["frame_age"] = round(time.time() - frame["time"], 2) if frame["time"] else None
    d["mode"] = control["mode"]
    d["settings"] = settings
    return d


def set_mode(mode):
    if mode not in MODES or mode == control["mode"]:
        return
    if mode == "stopped":
        control["reset"] = True
    elif control["mode"] == "stopped" and frame["time"]:
        frame["time"] = time.time()     # the glasses need a moment to notice Start; don't report them as lost
    control["mode"] = mode
    log(f"mode -> {mode}")
    with cond:
        cond.notify_all()


PAGE = """<!doctype html><html><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1"><title>EcoLens Live</title>
<style>
[hidden]{display:none!important}
html,body{margin:0;height:100%;background:#000;font-family:system-ui,sans-serif}
body{--bar:calc(64px + env(safe-area-inset-bottom));--ar:1.3333;box-sizing:border-box;padding-bottom:var(--bar);
  display:flex;align-items:center;justify-content:center;overflow:hidden}
#wrap{position:relative;width:min(100vw,calc((100vh - var(--bar)) * var(--ar)))}
#v{display:block;width:100%;height:auto}
#c{position:absolute;inset:0;width:100%;height:100%}
#mode{position:absolute;left:50%;top:50%;transform:translate(-50%,-50%);padding:8px 18px;border-radius:8px;
  background:rgba(0,0,0,.75);color:#fff;font:700 20px system-ui,sans-serif;letter-spacing:.08em;text-align:center}
#bar{position:fixed;left:0;right:0;bottom:0;display:flex;gap:8px;justify-content:center;
  padding:10px max(12px,env(safe-area-inset-right)) calc(10px + env(safe-area-inset-bottom)) max(12px,env(safe-area-inset-left));
  background:rgba(20,22,26,.92)}
#bar button,#panel button{flex:1;max-width:120px;padding:12px 6px;border:0;border-radius:8px;background:#30363d;
  color:#e6edf3;font:600 15px system-ui,sans-serif}
#bar button.on{background:#e6edf3;color:#0d1117}
#panel{position:fixed;inset:0;display:flex;align-items:center;justify-content:center;background:rgba(0,0,0,.6)}
#panel form{background:#161b22;color:#e6edf3;border-radius:12px;padding:18px;width:min(320px,90vw);display:grid;gap:14px}
#panel h2{margin:0;font-size:18px}
#panel label{display:flex;justify-content:space-between;align-items:center;gap:12px;font-size:15px}
#panel select{font-size:15px;padding:6px;border-radius:6px}
#panel .row{display:flex;gap:8px}
</style></head><body>
<div id="wrap"><img id="v" src="/stream" alt=""><canvas id="c"></canvas><div id="mode" hidden></div></div>
<div id="bar">
  <button data-mode="running">Start</button><button data-mode="paused">Pause</button>
  <button data-mode="stopped">Stop</button><button id="gear">Settings</button>
</div>
<div id="panel" hidden><form>
  <h2>Settings</h2>
  <label>Max objects <select name="max_items"><option>1</option><option>2</option><option>3</option>
    <option>4</option><option>5</option><option>6</option></select></label>
  <label>Gemini model <select name="model"><option value="full">Full (accurate)</option>
    <option value="lite">Lite (faster)</option></select></label>
  <label>Show sub-parts <input type="checkbox" name="subparts"></label>
  <div class="row"><button type="button" id="cancel">Cancel</button><button type="submit">Save</button></div>
</form></div>
<script>
const post=(path,data)=>fetch(path,{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(data)}).then(r=>r.json());
const modeEl=document.getElementById('mode'),panel=document.getElementById('panel'),form=panel.querySelector('form');
document.querySelectorAll('#bar [data-mode]').forEach(b=>b.onclick=()=>post('/control',{mode:b.dataset.mode}).then(showMode));
function showMode(d){
  document.querySelectorAll('#bar [data-mode]').forEach(b=>b.classList.toggle('on',b.dataset.mode===d.mode));
  const msg=d.mode==='stopped'?'STOPPED':d.frame_age===null?'WAITING FOR GLASSES':
    d.frame_age>3?'GLASSES DISCONNECTED':d.mode==='paused'?'PAUSED':'';
  modeEl.hidden=!msg;modeEl.textContent=msg;
}
let offline=false;
function serverLost(){offline=true;modeEl.hidden=false;modeEl.textContent='LAPTOP SERVER OFFLINE'}
function serverBack(){
  if(offline){offline=false;img.src='/stream?'+Date.now()}    // the old video connection died with the server
  if(img.naturalHeight)document.body.style.setProperty('--ar',img.naturalWidth/img.naturalHeight);
}
document.getElementById('gear').onclick=async()=>{
  const s=await (await fetch('/settings',{cache:'no-store'})).json();
  form.max_items.value=String(s.max_items);form.model.value=s.model;form.subparts.checked=s.subparts;panel.hidden=false;
};
document.getElementById('cancel').onclick=()=>panel.hidden=true;
form.onsubmit=e=>{e.preventDefault();
  post('/settings',{max_items:+form.max_items.value,model:form.model.value,subparts:form.subparts.checked}).then(()=>panel.hidden=true);
};
// Mirrors the glasses overlay (OverlayView.java): same colours, layout and text, scaled to this screen.
const COL={"RECYCLABLE":"#1565C0","COMPOSTABLE":"#2E7D32","GENERAL WASTE":"#C62828","E-WASTE":"#6A1B9A","HAZARDOUS":"#880E4F","SCANNING":"#9E9E9E"};
const PRI=["HAZARDOUS","E-WASTE","GENERAL WASTE","RECYCLABLE","COMPOSTABLE"];
const img=document.getElementById('v'),cv=document.getElementById('c');
const short=c=>c==="GENERAL WASTE"?"GEN. WASTE":c;
const title=s=>String(s).replace(/\\S+/g,w=>w[0].toUpperCase()+w.slice(1).toLowerCase());
function mainCat(it){
  if(it.parts.length===1)return it.parts[0].category;
  const cats=it.parts.map(p=>p.category);return PRI.find(c=>cats.includes(c))||"GENERAL WASTE";
}
function pill(g,text,cx,y,size,bg,fg,s){
  g.font=`bold ${size}px system-ui,sans-serif`;
  const tw=g.measureText(text).width,pad=4*s;
  g.fillStyle=bg;g.beginPath();g.roundRect(cx-tw/2-pad,y-size-pad/2,tw+pad*2,size+pad*1.5,4*s);g.fill();
  g.fillStyle=fg;g.fillText(text,cx-tw/2,y);
}
function draw(d){
  const items=d.age!==null&&d.age<3?d.items:[];
  const dpr=window.devicePixelRatio||1,w=img.clientWidth,h=img.clientHeight,s=w/640;
  cv.width=w*dpr;cv.height=h*dpr;
  const g=cv.getContext('2d');g.scale(dpr,dpr);
  for(const it of items){
    const [l,t,r,b]=it.box,col=COL[mainCat(it)],cx=(l+r)/2*w,cy=(t+b)/2*h;
    g.strokeStyle=col;g.lineWidth=3*s;g.beginPath();
    g.ellipse(cx,cy,(r-l)/2*w,(b-t)/2*h,0,0,Math.PI*2);g.stroke();
    pill(g,title(it.label),cx,Math.max(21*s,t*h),17*s,'rgba(0,0,0,.73)','#fff',s);
    if(it.parts.length>1){
      const lh=17*s,y0=cy-it.parts.length*lh/2+13*s;
      it.parts.forEach((p,i)=>pill(g,`${p.name}: ${short(p.category)}`,cx,y0+i*lh,13*s,'rgba(255,255,255,.95)',COL[p.category]||'#555',s));
    }else{
      pill(g,short(mainCat(it)),cx,cy+6*s,15*s,'rgba(255,255,255,.95)',col,s);
    }
  }
}
async function tick(){
  let d=null;
  try{d=await (await fetch('/detections',{cache:'no-store',signal:AbortSignal.timeout(3000)})).json()}catch(e){}
  if(d){serverBack();showMode(d);draw(d)}else{serverLost();draw({items:[],age:null})}
  setTimeout(tick,200);
}
img.addEventListener('load',()=>draw({items:[],age:null}),{once:true});
tick();
</script></body></html>"""


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *args):
        pass

    def send_body(self, body, ctype):
        self.send_response(200)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(body)

    def do_POST(self):
        body = self.rfile.read(int(self.headers.get("Content-Length", 0)))
        if self.path == "/frame":
            if control["mode"] != "stopped":
                with cond:
                    frame["jpeg"] = body
                    frame["id"] += 1
                    frame["time"] = time.time()
                    cond.notify_all()
            self.send_body(json.dumps(snapshot()).encode(), "application/json")
            return
        try:
            data = json.loads(body or b"{}")
        except ValueError:
            self.send_error(400, "invalid JSON")
            return
        if self.path == "/control":
            set_mode(data.get("mode"))
            self.send_body(json.dumps(snapshot()).encode(), "application/json")
        elif self.path == "/settings":
            global settings
            try:
                new = clean_settings(data, settings)
            except (TypeError, ValueError):
                self.send_error(400, "invalid settings")
                return
            settings = new
            save_settings(settings)
            log(f"settings -> {settings}")
            self.send_body(json.dumps(settings).encode(), "application/json")
        else:
            self.send_error(404)

    def do_GET(self):
        if self.path == "/":
            self.send_body(PAGE.encode(), "text/html; charset=utf-8")
        elif self.path.startswith("/detections"):
            self.send_body(json.dumps(snapshot()).encode(), "application/json")
        elif self.path == "/settings":
            self.send_body(json.dumps(settings).encode(), "application/json")
        elif self.path.split("?")[0] == "/stream":
            self.stream()
        else:
            self.send_error(404)

    def stream(self):
        self.send_response(200)
        self.send_header("Content-Type", "multipart/x-mixed-replace; boundary=frame")
        self.send_header("Cache-Control", "no-store")
        self.send_header("Connection", "close")
        self.end_headers()
        last = -1
        try:
            while True:
                with cond:
                    cond.wait_for(lambda: frame["id"] != last, timeout=5)
                    jpeg, last = frame["jpeg"], frame["id"]
                if jpeg is None:
                    continue
                self.wfile.write(b"--frame\r\nContent-Type: image/jpeg\r\nContent-Length: %d\r\n\r\n" % len(jpeg)
                                 + jpeg + b"\r\n")
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError):
            pass


def main():
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    threading.Thread(target=detector_worker, daemon=True).start()
    server = ThreadingHTTPServer(("0.0.0.0", PORT), Handler)
    server.daemon_threads = True
    ips = sorted({ip for ip in socket.gethostbyname_ex(socket.gethostname())[2] if not ip.startswith("127.")})
    log(f"EcoLens server on port {PORT}, settings {settings}")
    for ip in ips:
        log(f"  phone view:  http://{ip}:{PORT}/")
    server.serve_forever()


if __name__ == "__main__":
    main()
