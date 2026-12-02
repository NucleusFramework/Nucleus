"""Torture bench for the web WebView, driven through examples/webview-web-demo.

Headless Chrome (SwiftShader provides WebGL2) checks every scenario of the demo and compares the
iframe's place with the bounds Compose reports. Needs Python Playwright and a Chrome.

    ./gradlew :examples:webview-web-demo:wasmJsBrowserDevelopmentExecutableDistribution
    python3 -m http.server 8791 --bind 127.0.0.1 \
        --directory examples/webview-web-demo/build/dist/wasmJs/developmentExecutable &
    python3 examples/webview-web-demo/torture.py http://127.0.0.1:8791/ 1   # device pixel ratio
    python3 examples/webview-web-demo/torture.py http://127.0.0.1:8791/ 2
    python3 examples/webview-web-demo/torture.py http://127.0.0.1:8791/ 1 focus  # focus only

CHROME overrides the browser executable (default /usr/bin/google-chrome).
"""
import json
import os
import sys

from playwright.sync_api import sync_playwright

BASE = sys.argv[1] if len(sys.argv) > 1 else "http://127.0.0.1:8791/"
DPR = float(sys.argv[2]) if len(sys.argv) > 2 else 1.0

HELPER = r"""
window.H = {
  iframes(){ const out=[]; const walk=(root)=>{ root.querySelectorAll('*').forEach(e=>{ if(e.tagName==='IFRAME') out.push(e); if(e.shadowRoot) walk(e.shadowRoot); }); }; walk(document); return out; },
  app(){ return document.getElementById('app').getBoundingClientRect(); },
  info(){ const a=this.app(); return this.iframes().map(f=>{ const r=f.getBoundingClientRect(); const w=f.parentElement; let title='?'; try{title=f.contentDocument.title}catch(e){title='xo'}; let marker; try{marker=f.contentWindow.marker}catch(e){marker='xo'}; return {title, rect:[r.left-a.left,r.top-a.top,r.width,r.height], vis:getComputedStyle(w).visibility, clip:w.style.clipPath, marker}; }); },
  cmp(){ const res=[]; for(const i of this.info()){ const b=(window.wv||{})['bounds:'+i.title]; if(!b){res.push({t:i.title,nob:true,vis:i.vis});continue;} const [u]=b.split('|'); const [x,y,w,h]=u.split(',').map(Number); const ok=Math.abs(i.rect[0]-x)<=1&&Math.abs(i.rect[1]-y)<=1&&Math.abs(i.rect[2]-w)<=1.5&&Math.abs(i.rect[3]-h)<=1.5; res.push({t:i.title, ok, iframe:i.rect.map(v=>Math.round(v*10)/10), compose:[x,y,w,h], vis:i.vis, clip:i.clip, marker:i.marker}); } return res; },
  wait(ms){ return new Promise(r=>setTimeout(r,ms)); },
  frames(n){ return new Promise(r=>{let k=0; const f=()=>{ if(++k>=n) r(); else requestAnimationFrame(f);}; requestAnimationFrame(f);}); },
  mark(){ this.iframes().forEach(f=>{ try{ f.contentWindow.marker = f.contentWindow.marker || f.contentDocument.title; }catch(e){} }); },
};
"""

failures = []
log = []


def check(name, cond, detail=None):
    log.append(("PASS" if cond else "FAIL") + f"  {name}" + ("" if cond or detail is None else f"  -> {json.dumps(detail)[:600]}"))
    if not cond:
        failures.append(name)


def main():
    with sync_playwright() as p:
        browser = p.chromium.launch(
            executable_path=os.environ.get("CHROME", "/usr/bin/google-chrome"),
            headless=True,
            args=["--use-angle=swiftshader", "--enable-unsafe-swiftshader", "--ignore-gpu-blocklist"],
        )
        ctx = browser.new_context(viewport={"width": 1400, "height": 1000}, device_scale_factor=DPR)
        page = ctx.new_page()
        errors = []
        page.on("pageerror", lambda e: errors.append(str(e)))
        page.on("console", lambda m: errors.append(m.text) if m.type == "error" and "404" not in m.text else None)
        page.on("response", lambda r: errors.append("404 " + r.url) if r.status == 404 and not r.url.endswith("favicon.ico") else None)

        counter = [0]

        def open_scenario(s):
            counter[0] += 1
            page.goto(BASE + f"?r={counter[0]}#" + s)
            page.wait_for_function("window.wv && window.wv.scenario", timeout=30000)
            page.evaluate(HELPER)
            page.wait_for_timeout(1200)

        def ev(js):
            return page.evaluate(js)

        def cmd(c, frames=4):
            ev(f"(async()=>{{ wvCmd({json.dumps(c)}); await H.frames({frames}); }})()")

        ONLY_FOCUS = len(sys.argv) > 3 and sys.argv[3] == "focus"
        if not ONLY_FOCUS:
            # ---------- scroll: clip / hide / position, no reload ----------
            open_scenario("scroll")
            check("webgl2 present", ev("!document.body.innerText.includes('requires WebGL2')"))
            ev("H.mark()")
            bad = []
            for s in range(0, 1101, 25):
                cmd(f"scroll:{s}")
                x = ev("H.cmp()")[0]
                top = 74 + 300 - s / DPR
                bottom = top + 200
                vt, vb = max(top, 74), min(bottom, 474)
                if vb <= vt:
                    if x["vis"] != "hidden":
                        bad.append({"s": s, "expected": "hidden", "x": x})
                else:
                    parts = [int(v.replace("px", "")) for v in x["clip"].replace("inset(", "").replace(")", "").split()]
                    t, r, b, l = (parts * 4)[:4] if len(parts) == 1 else (
                        [parts[0], parts[1], parts[0], parts[1]] if len(parts) == 2 else
                        ([parts[0], parts[1], parts[2], parts[1]] if len(parts) == 3 else parts))
                    if not x["ok"] or x["vis"] != "visible" or abs(t - (vt - top)) > 1.5 or abs(b - (bottom - vb)) > 1.5:
                        bad.append({"s": s, "x": x})
            check("scroll: 45 positions aligned, clipped, hidden when out", not bad, bad[:3])
            cmd("scroll:0")
            check("scroll: iframe never reloaded", ev("H.info()[0].marker") == "S1")
            check("scroll: single iframe", ev("H.iframes().length") == 1)

            # ---------- window resize ----------
            for w, h in [(900, 700), (1600, 1100), (500, 600), (1400, 1000)]:
                page.set_viewport_size({"width": w, "height": h})
                page.wait_for_timeout(400)
                x = ev("H.cmp()")[0]
                check(f"resize {w}x{h}: aligned", x["ok"], x)

            # ---------- lazy list ----------
            open_scenario("lazy")
            maxi = 0
            bad = []
            for j in [0, 4, 9, 13, 17, 22, 26, 29, 11, 2, 29, 0]:
                cmd(f"lazy:{j}")
                page.wait_for_timeout(1000)
                r = ev("H.cmp()")
                maxi = max(maxi, len(r))
                bad += [{"j": j, **x} for x in r if x.get("nob") or (x["vis"] == "visible" and not x["ok"])]
            check("lazy: every visible iframe aligned after jumps", not bad, bad[:3])
            for i in range(150):
                ev(f"wvCmd('lazyBy:{180 if i % 20 < 10 else -180}')")
                ev("H.frames(1)")
            page.wait_for_timeout(1500)
            r = ev("H.cmp()")
            maxi = max(maxi, len(r))
            bad = [x for x in r if x.get("nob") or (x["vis"] == "visible" and not x["ok"])]
            check("lazy: aligned after 150 fling frames", not bad, bad[:3])
            check(f"lazy: bounded iframe count (max {maxi})", maxi <= 6)

            # ---------- multi: insert/remove without reloading others, flap, wobble ----------
            open_scenario("multi")
            ev("H.mark()")
            for c in ["insert", "append", "insert", "removeFirst"]:
                cmd(c)
                page.wait_for_timeout(1000)
                ev("H.mark()")
            snap = ev("H.cmp()")
            check("multi: order M3 M1 M2 M4", [x["t"] for x in snap] == ["M3", "M1", "M2", "M4"], snap)
            check("multi: all aligned", all(x["ok"] for x in snap), snap)
            check("multi: surviving iframes not reloaded", ev("H.info().filter(i=>['M1','M2'].includes(i.title)).every(i=>i.marker===i.title)"))
            cmd("wobble:200", 210)
            page.wait_for_timeout(300)
            snap = ev("H.cmp()")
            check("multi: aligned after 200 per-frame resizes", all(x["ok"] for x in snap), snap)
            cmd("flap:201", 215)
            page.wait_for_timeout(800)
            check("multi: 0 iframe after 201 flaps (hidden)", ev("H.iframes().length") == 0)
            cmd("toggle")
            page.wait_for_timeout(1500)
            snap = ev("H.cmp()")
            check("multi: 4 iframes back, aligned", len(snap) == 4 and all(x["ok"] for x in snap), snap)

            # ---------- move (movableContentOf) ----------
            open_scenario("move")
            ev("H.mark()")
            moves = []
            for _ in range(6):
                cmd("move")
                page.wait_for_timeout(700)
                x = ev("H.cmp()")
                moves.append({"n": len(x), "ok": all(i["ok"] for i in x), "marker": x[0].get("marker") if x else None, "x": x[0]["iframe"][0] if x else None})
            check("move: one aligned iframe after each move", all(m["n"] == 1 and m["ok"] for m in moves), moves)
            log.append(f"INFO  move: marker kept across moves = {[m['marker'] for m in moves]}")

            # ---------- nav + bridge ----------
            open_scenario("nav")
            page.wait_for_timeout(800)
            st = lambda: ev("wv.nav.replace(location.origin,'') + ' @' + H.iframes()[0].contentWindow.location.href.replace(location.origin,'')")
            seq = {}
            seq["initial"] = st()
            for c in ["load:page2.html", "load:page3.html", "back", "forward",
                      "html:<html><head><title>inline</title></head><body>inline</body></html>", "load:page1.html"]:
                cmd(c)
                page.wait_for_timeout(1300)
                seq[c[:12]] = st()
            ev("H.iframes()[0].contentDocument.getElementById('next').click()")
            page.wait_for_timeout(1300)
            seq["link"] = st()
            check("nav: initial page1", seq["initial"].startswith("Finished|/page1.html|page1"), seq)
            check("nav: load page2", seq["load:page2.h"].startswith("Finished|/page2.html|page2"), seq)
            check("nav: back -> page2", seq["back"].startswith("Finished|/page2.html|page2") and seq["back"].endswith("/page2.html"), seq)
            check("nav: forward -> page3", seq["forward"].startswith("Finished|/page3.html|page3"), seq)
            check("nav: html", seq["html:<html><"].startswith("Finished|about:srcdoc|inline"), seq)
            check("nav: url after html really navigates", seq["load:page1.h"].endswith("@/page1.html") and "|page1|" in seq["load:page1.h"], seq)
            check("nav: link click reported", seq["link"].startswith("Finished|/page2.html|page2"), seq)
            cmd("eval:document.title + '/' + 6*7")
            page.wait_for_timeout(600)
            check("nav: evaluateJavaScript", ev("wv.eval") == "page2/42", ev("wv.eval"))
            reply = ev("""(async()=>{ const w=H.iframes()[0].contentWindow; return await Promise.race([new Promise(r=>w.kmpJsBridge.callNative('echo','{"x":9}',r)), H.wait(2000).then(()=>'timeout')]); })()""")
            check("nav: JS bridge round trip", reply == 'echo:{"x":9}', reply)
            # Another origin: the same server through the other loopback name.
            other = BASE.replace("127.0.0.1", "localhost") if "127.0.0.1" in BASE else BASE.replace("localhost", "127.0.0.1")
            cmd("load:" + other + "page3.html")
            page.wait_for_timeout(1500)
            nav = ev("wv.nav")
            readable = ev("(()=>{ try { return H.iframes()[0].contentDocument ? 'yes' : 'no' } catch (e) { return 'blocked' } })()")
            check("nav: cross-origin page loads, reported by its requested URL", nav.startswith("Finished|" + other + "page3.html") and readable != "yes", [nav, readable])
            cmd("eval:1+1")
            page.wait_for_timeout(600)
            check("nav: evaluateJavaScript on a cross-origin page reports the error", ev("wv.eval").startswith("Error"), ev("wv.eval"))
            cmd("load:page1.html")
            page.wait_for_timeout(1500)
            check("nav: back to a same-origin page", ev("wv.nav").startswith("Finished|" + BASE + "page1.html|page1"), ev("wv.nav"))

            # ---------- background setting ----------
            open_scenario("bg")
            bg = ev("getComputedStyle(H.iframes()[0]).backgroundColor")
            import re as _re
            nums = [float(v) for v in _re.findall(r"[0-9.]+", bg)]
            rgb = [round(v * 255) for v in nums[:3]] if bg.startswith("color(srgb") else [int(v) for v in nums[:3]]
            check("bg: wasm backgroundColor setting applied (0x112233)", rgb == [17, 34, 51], bg)

        # ---------- focus ----------
        def focus_state():
            return ev("""(()=>{ const f=H.iframes()[0]; const d=f&&f.contentDocument; const raw=(()=>{ let r=null; const walk=(root)=>root.querySelectorAll('*').forEach(e=>{ if(e.id==='raw') r=e; if(e.shadowRoot) walk(e.shadowRoot); }); walk(document); return r; })();
              return {fields: wv.fields, in1: d?d.getElementById('in').value:null, in2: d?d.getElementById('in2').value:null, raw: raw?raw.value:null,
                      inner: d? (d.activeElement&&(d.activeElement.id||d.activeElement.tagName)) : null}; })()""")

        first_field = (53 + 8 + 60, 37 + 24 + 8 + 10)

        def step(keys, text):
            for k in keys:
                page.keyboard.press(k)
                page.wait_for_timeout(300)
            page.keyboard.type(text)
            page.wait_for_timeout(150)

        def walk(scn):
            open_scenario(scn)
            page.mouse.click(*first_field)
            page.wait_for_timeout(300)
            page.keyboard.type("A")
            trace = [focus_state()]
            for keys, t in [(["Tab"], "B"), (["Tab"], "C"), (["Tab"], "D"), (["Shift+Tab"], "E"), (["Shift+Tab"], "F")]:
                step(keys, t)
                trace.append(focus_state())
            return trace

        for scn in ["focus0", "focusRaw", "focus"]:
            tr = walk(scn)
            log.append(f"INFO  {scn} Tab walk: " + " ; ".join(f"{t['fields']} in={t['in1']},{t['in2']} raw={t['raw']}" for t in tr))
        last = tr[-1]
        check("focus: Tab A first, B in, C in2, D second", tr[3]["fields"] == "A|D" and tr[3]["in1"] == "B" and tr[3]["in2"] == "C", tr[3])
        # Tab into an input selects its text natively: F may replace B.
        check("focus: Shift+Tab E in2, F in", last["in2"] == "CE" and last["in1"] in ("BF", "F") and last["fields"] == "A|D", last)

        open_scenario("focus")
        r = ev("(()=>{ const f=H.iframes()[0]; const fr=f.getBoundingClientRect(); const e=f.contentDocument.getElementById('in2').getBoundingClientRect(); return [fr.left+e.left+e.width/2, fr.top+e.top+e.height/2]; })()")
        page.mouse.click(*r)
        page.wait_for_timeout(300)
        page.keyboard.type("mm")
        s1 = focus_state()
        check("focus: click on in2 types into in2 (no focus stolen to in)", s1["in2"] == "mm" and s1["in1"] == "", s1)
        page.mouse.click(*first_field)
        page.wait_for_timeout(300)
        page.keyboard.type("kk")
        s2 = focus_state()
        log.append(f"INFO  click back into Compose then 'kk': {s2}")
        compose_back = s2["fields"].split("|")[0]

        open_scenario("focusRaw")
        rr = ev("(()=>{ let r=null; const walk=(root)=>root.querySelectorAll('*').forEach(e=>{ if(e.id==='raw') r=e; if(e.shadowRoot) walk(e.shadowRoot); }); walk(document); const b=r.getBoundingClientRect(); return [b.left+20,b.top+b.height/2]; })()")
        page.mouse.click(*rr)
        page.wait_for_timeout(300)
        page.keyboard.type("rr")
        page.mouse.click(*first_field)
        page.wait_for_timeout(300)
        page.keyboard.type("kk")
        raw_back = focus_state()
        log.append(f"INFO  control focusRaw: click raw input 'rr', click back Compose 'kk': {raw_back}")
        check("focus: click back into Compose behaves like Compose's own interop (control)",
              compose_back == raw_back["fields"].split("|")[0] and compose_back.startswith("k"), [s2, raw_back])

        check("no page errors", not errors, errors[:5])
        browser.close()


try:
    main()
finally:
    print("\n".join(log))
print(f"\n{len(failures)} failure(s)" + (": " + ", ".join(failures) if failures else ""))
sys.exit(1 if failures else 0)
