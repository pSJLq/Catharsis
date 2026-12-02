// 3D throw for the donate joke. Loaded lazily by site.js when the visitor picks the axe or the tomato.
// A transparent WebGL canvas covers the viewport. World units are CSS pixels on the plane z = 0, which is the
// avatar's plane; the camera looks down -z from camZ, so things nearer than z = 0 are bigger on screen.
//  - aiming: the axe is held in the foreground (z > 0), big, its head angled at the cursor;
//  - throw: short wind-up, then it flies away from the viewer, spinning end over end around a horizontal axis,
//    with ghost copies as a motion trail;
//  - impact: it hits the point under the cursor edge first and sticks with the handle toward the viewer. The part
//    that would be inside the picture is clipped away at z = 0. Cracks, shards cut from the portrait, a flash and
//    a short shake go with it. After a while it fades.
import {
  WebGLRenderer, Scene, PerspectiveCamera, Group, Mesh, MeshStandardMaterial, MeshBasicMaterial,
  BufferGeometry, Float32BufferAttribute, LatheGeometry, SphereGeometry, CylinderGeometry, TorusGeometry,
  ExtrudeGeometry, Shape, DirectionalLight, HemisphereLight, Vector2, Vector3, Quaternion, Matrix4, Plane,
  CanvasTexture, Texture, SRGBColorSpace, DoubleSide, PMREMGenerator, MathUtils, ACESFilmicToneMapping, ConeGeometry
} from 'three';
import { RoomEnvironment } from 'three/examples/jsm/environments/RoomEnvironment.js';

const FOV = 36;
const X_AXIS = new Vector3(1, 0, 0);
const TAU = Math.PI * 2;
// Axe model (handle length about 1, origin at the handle butt, +Y toward the head, +X toward the cutting edge,
// +Z is the flat face). The edge midpoint is the pivot, so the root sits where the blade bites.
const PIVOT = new Vector3(0.425, 0.905, 0);
const COM = new Vector3(0.12, 0.6, 0);
const GRIP = new Vector3(0, 0.3, 0);
const COM_REL = COM.clone().sub(PIVOT);
const GRIP_REL = GRIP.clone().sub(PIVOT);

const smooth = (t) => t * t * (3 - 2 * t);
const lerp = (a, b, t) => a + (b - a) * t;

function woodTexture() {
  const c = document.createElement('canvas');
  c.width = 96; c.height = 384;
  const g = c.getContext('2d');
  g.fillStyle = '#7a4d25';
  g.fillRect(0, 0, c.width, c.height);
  for (let i = 0; i < 120; i++) {
    const x = Math.random() * c.width;
    const w = 0.6 + Math.random() * 2.4;
    const a = 0.05 + Math.random() * 0.2;
    g.fillStyle = Math.random() < 0.55 ? 'rgba(32,16,5,' + a + ')' : 'rgba(205,145,80,' + a + ')';
    g.beginPath();
    g.moveTo(x, 0);
    for (let y = 0; y <= c.height; y += 24) g.lineTo(x + Math.sin(y * 0.02 + i) * 2, y);
    for (let y = c.height; y >= 0; y -= 24) g.lineTo(x + w + Math.sin(y * 0.02 + i) * 2, y);
    g.closePath();
    g.fill();
  }
  for (let k = 0; k < 4; k++) {
    const x = Math.random() * c.width, y = Math.random() * c.height;
    const grad = g.createRadialGradient(x, y, 0, x, y, 12);
    grad.addColorStop(0, 'rgba(30,14,4,0.55)');
    grad.addColorStop(1, 'rgba(30,14,4,0)');
    g.fillStyle = grad;
    g.fillRect(x - 12, y - 12, 24, 24);
  }
  const t = new CanvasTexture(c);
  t.colorSpace = SRGBColorSpace;
  t.anisotropy = 2;
  return t;
}

function bladeGeometry() {
  const S = 14, Rn = 10;
  const pos = [], col = [], idx = [];
  const point = (s, r, side) => {
    const bx = 0.06, by = 1.07 - 0.23 * s;
    const ex = 0.34 + 0.1 * Math.sin(Math.PI * s) - 0.03 * s, ey = 1.19 - 0.57 * s;
    const x = bx + (ex - bx) * r;
    let y = by + (ey - by) * r;
    y += -0.035 * Math.sin(Math.PI * r) * (1 - 2 * s);
    const taper = 1 - 0.35 * Math.abs(1 - 2 * s);
    const hz = (0.052 * Math.pow(1 - r, 0.9) + 0.0025) * taper;
    return [x, y, side * hz];
  };
  const color = (s, r) => {
    const n = 0.045 * (Math.sin(s * 23 + r * 17) + Math.sin(s * 41 - r * 9)) * 0.5;
    const t = Math.max(0, (r - 0.78) / 0.22);
    const rr = r * r;
    const c = lerp(0.2 + n + 0.22 * rr, 0.86, Math.pow(t, 1.2));
    col.push(c * 0.96, c, c * 1.05);
  };
  for (const side of [1, -1]) {
    const base = pos.length / 3;
    for (let i = 0; i <= S; i++) {
      for (let j = 0; j <= Rn; j++) {
        const p = point(i / S, j / Rn, side);
        pos.push(p[0], p[1], p[2]);
        color(i / S, j / Rn);
      }
    }
    for (let i = 0; i < S; i++) {
      for (let j = 0; j < Rn; j++) {
        const a = base + i * (Rn + 1) + j, b = a + 1, c = a + Rn + 1, d = c + 1;
        if (side > 0) idx.push(a, c, b, b, c, d);
        else idx.push(a, b, c, b, d, c);
      }
    }
  }
  for (const s of [0, 1]) {
    const base = pos.length / 3;
    for (let j = 0; j <= Rn; j++) {
      const t = point(s, j / Rn, 1), b = point(s, j / Rn, -1);
      pos.push(t[0], t[1], t[2], b[0], b[1], b[2]);
      col.push(0.14, 0.15, 0.16, 0.14, 0.15, 0.16);
    }
    for (let j = 0; j < Rn; j++) {
      const a = base + j * 2;
      if (s === 0) idx.push(a, a + 1, a + 2, a + 1, a + 3, a + 2);
      else idx.push(a, a + 2, a + 1, a + 1, a + 2, a + 3);
    }
  }
  const g = new BufferGeometry();
  g.setAttribute('position', new Float32BufferAttribute(pos, 3));
  g.setAttribute('color', new Float32BufferAttribute(col, 3));
  g.setIndex(idx);
  g.computeVertexNormals();
  return g;
}

function build(opts) {
  const face = opts.face, layer = opts.layer, faceImg = opts.faceImg;
  const reduced = !!opts.reduced;
  const coarse = !!opts.coarse;
  const canvas = document.createElement('canvas');
  canvas.className = 'tip3d';
  canvas.setAttribute('aria-hidden', 'true');
  canvas.style.display = 'none';
  document.body.appendChild(canvas);
  const renderer = new WebGLRenderer({ canvas, alpha: true, antialias: !coarse, powerPreference: 'default' });
  if (!renderer.getContext()) throw new Error('no webgl');
  const dpr = Math.min(window.devicePixelRatio || 1, coarse ? 1.25 : 1.75);
  renderer.setPixelRatio(dpr);
  renderer.toneMapping = ACESFilmicToneMapping;
  renderer.toneMappingExposure = 0.9;
  renderer.setClearColor(0x000000, 0);
  renderer.localClippingEnabled = false;
  const clip = new Plane(new Vector3(0, 0, 1), 0); // keeps z >= 0: whatever is behind the portrait is hidden
  renderer.clippingPlanes = [clip];

  const scene = new Scene();
  const cam = new PerspectiveCamera(FOV, 1, 1, 5000);
  let W = 1, H = 1, camZ = 1000, L = 100;
  const pm = new PMREMGenerator(renderer);
  scene.environment = pm.fromScene(new RoomEnvironment(), 0.04).texture;
  scene.environmentIntensity = 0.9;
  pm.dispose();
  const sun = new DirectionalLight(0xfff0dc, 2.2);
  sun.position.set(-320, 520, 700);
  scene.add(sun);
  scene.add(new HemisphereLight(0xcdd8ff, 0x1c140c, 0.45));

  function resize() {
    W = Math.max(1, window.innerWidth);
    H = Math.max(1, window.innerHeight);
    renderer.setSize(W, H, false);
    cam.aspect = W / H;
    camZ = (H / 2) / Math.tan(MathUtils.degToRad(FOV / 2));
    cam.position.set(0, 0, camZ);
    cam.far = camZ * 4;
    cam.updateProjectionMatrix();
    L = Math.max(86, Math.min(132, Math.min(W, H) * 0.16));
  }
  resize();
  window.addEventListener('resize', resize);

  const toWorld = (sx, sy, z, out) => {
    const k = (camZ - z) / camZ;
    return (out || new Vector3()).set((sx - W / 2) * k, (H / 2 - sy) * k, z);
  };

  // ---- shared geometry and materials
  const wood = woodTexture();
  const geo = {
    blade: bladeGeometry(),
    handle: (() => {
      const pts = [[0, 0], [0.03, 0], [0.041, 0.012], [0.038, 0.04], [0.03, 0.1], [0.025, 0.22], [0.0225, 0.45], [0.0225, 0.7], [0.0255, 0.9], [0.028, 1.045], [0, 1.045]].map((p) => new Vector2(p[0], p[1]));
      return new LatheGeometry(pts, 14);
    })(),
    eye: (() => {
      const sh = new Shape();
      sh.moveTo(-0.09, 0.86); sh.lineTo(0.07, 0.83); sh.lineTo(0.07, 1.075); sh.lineTo(-0.03, 1.09); sh.lineTo(-0.09, 1.02); sh.closePath();
      const g = new ExtrudeGeometry(sh, { depth: 0.088, bevelEnabled: true, bevelThickness: 0.01, bevelSize: 0.01, bevelSegments: 2, steps: 1 });
      g.translate(0, 0, -0.044);
      return g;
    })(),
    wrap: new CylinderGeometry(0.029, 0.029, 0.17, 12),
    ring: new TorusGeometry(0.0295, 0.0045, 6, 14),
    rivet: new SphereGeometry(0.016, 8, 6),
    tomato: (() => {
      const g = new SphereGeometry(1, 22, 16);
      const p = g.attributes.position;
      for (let i = 0; i < p.count; i++) {
        let x = p.getX(i), y = p.getY(i), z = p.getZ(i);
        const top = Math.max(0, (y - 0.62) / 0.38);
        y -= 0.22 * top * top;
        const a = Math.atan2(z, x);
        const lobe = 1 + 0.035 * Math.sin(a * 5);
        p.setXYZ(i, x * lobe, y * 0.88, z * lobe);
      }
      g.computeVertexNormals();
      return g;
    })(),
    leaf: new ConeGeometry(0.16, 0.5, 4),
    stem: new CylinderGeometry(0.05, 0.06, 0.26, 6),
    drop: new SphereGeometry(1, 6, 4)
  };
  const proto = {
    steel: new MeshStandardMaterial({ vertexColors: true, metalness: 0.7, roughness: 0.4, side: DoubleSide }),
    eye: new MeshStandardMaterial({ color: 0x555b62, metalness: 0.75, roughness: 0.42 }),
    wood: new MeshStandardMaterial({ map: wood, roughness: 0.72, metalness: 0 }),
    leather: new MeshStandardMaterial({ color: 0x2e1a0d, roughness: 0.85, metalness: 0 }),
    rivet: new MeshStandardMaterial({ color: 0x9aa0a6, metalness: 1, roughness: 0.3 }),
    tomato: new MeshStandardMaterial({ color: 0xc2281d, roughness: 0.26, metalness: 0 }),
    green: new MeshStandardMaterial({ color: 0x3f7d2a, roughness: 0.6, metalness: 0, side: DoubleSide })
  };
  const ghostSteel = new MeshBasicMaterial({ color: 0x8e96a0, transparent: true, depthWrite: false });
  const ghostWood = new MeshBasicMaterial({ color: 0x8a5a2e, transparent: true, depthWrite: false });
  const GHOST_OP = [0.26, 0.2, 0.15, 0.1, 0.06, 0.03];
  const GHOST_DT = 14;

  function axeMats() {
    return { steel: proto.steel.clone(), eye: proto.eye.clone(), wood: proto.wood.clone(), leather: proto.leather.clone(), rivet: proto.rivet.clone() };
  }
  function buildAxe(mats, ghost) {
    const root = new Group();
    const body = new Group();
    body.position.copy(PIVOT).multiplyScalar(-1);
    root.add(body);
    const m = (g, mat) => { const x = new Mesh(g, mat); body.add(x); return x; };
    const blade = m(geo.blade, ghost ? ghostSteel : mats.steel);
    const eye = m(geo.eye, ghost ? ghostSteel : mats.eye);
    const handle = m(geo.handle, ghost ? ghostWood : mats.wood);
    handle.scale.z = 0.8;
    if (!ghost) {
      const wrap = m(geo.wrap, mats.leather);
      wrap.position.set(0, 0.72, 0);
      wrap.scale.z = 0.8;
      for (const y of [0.65, 0.69, 0.73, 0.77, 0.8]) {
        const r = m(geo.ring, mats.leather);
        r.position.set(0, y, 0);
        r.rotation.x = Math.PI / 2;
        r.scale.set(1, 1, 1);
        r.scale.y = 0.8;
      }
      for (const z of [0.056, -0.056]) {
        const rv = m(geo.rivet, mats.rivet);
        rv.position.set(0.0, 0.98, z);
        rv.scale.z = 0.5;
      }
    }
    root.userData = { blade, eye, handle };
    return root;
  }
  function buildTomato(ghost) {
    const root = new Group();
    const mat = proto.tomato.clone();
    root.add(new Mesh(geo.tomato, mat));
    const gm = proto.green.clone();
    for (let i = 0; i < 5; i++) {
      const leaf = new Mesh(geo.leaf, gm);
      const a = (i / 5) * TAU;
      leaf.position.set(Math.cos(a) * 0.1, 0.8, Math.sin(a) * 0.1);
      leaf.rotation.set(Math.sin(a) * 1.35, 0, -Math.cos(a) * 1.35);
      leaf.scale.set(0.6, 0.55, 0.12);
      root.add(leaf);
    }
    const stem = new Mesh(geo.stem, gm);
    stem.position.set(0, 0.88, 0);
    root.add(stem);
    root.userData = { mat, green: gm };
    return root;
  }
  // ---- state
  let held = null; // { kind, root, ax, ay (smoothed screen anchor) }
  const flights = [], stuck = [], fx = [];
  const ptr = { x: W * 0.5, y: H * 0.7, has: false, fine: !coarse };
  let raf = 0, lastT = 0;
  const reticle = document.createElement('div');
  reticle.className = 'tip-reticle';
  reticle.hidden = true;
  document.body.appendChild(reticle);

  function faceInfo() {
    const r = face.getBoundingClientRect();
    return { l: r.left, t: r.top, w: r.width, h: r.height, cx: r.left + r.width / 2, cy: r.top + r.height / 2, r: Math.min(r.width, r.height) / 2 };
  }

  // ---- poses. A pose is the centre of mass in world space plus an orientation; the root is placed from it.
  function place(obj, com, q) {
    obj.root.quaternion.copy(q);
    const rel = obj.kind === 'axe' ? COM_REL.clone().multiplyScalar(L).applyQuaternion(q) : new Vector3();
    obj.root.position.copy(com).sub(rel);
  }
  function heldPose(kind, ax, ay, tx, ty) {
    const z = camZ * (kind === 'axe' ? 0.42 : 0.5);
    const aW = toWorld(ax, ay, z);
    if (kind === 'tomato') {
      return { com: aW, q: new Quaternion().setFromAxisAngle(new Vector3(0.3, 1, 0.2).normalize(), 0.5) };
    }
    // Held like in a hand: head up and leaning toward the avatar, a little tipped away from the viewer.
    const tW = toWorld(tx, ty, 0);
    const lean = Math.max(-1, Math.min(1, (tW.x - aW.x) / (0.5 * camZ)));
    const d = new Vector3(lean * 0.5, 0.82, -0.32).normalize();
    const toCam = new Vector3(0, 0, camZ).sub(aW).normalize();
    const zf = toCam.clone().sub(d.clone().multiplyScalar(toCam.dot(d))).normalize();
    const xe = new Vector3().crossVectors(d, zf).normalize();
    const flip = lean < 0 ? Math.PI : 0;
    const roll = new Quaternion().setFromAxisAngle(d, flip + (lean < 0 ? -0.28 : 0.28));
    xe.applyQuaternion(roll);
    zf.applyQuaternion(roll);
    const q = new Quaternion().setFromRotationMatrix(new Matrix4().makeBasis(xe, d, zf));
    const grip = GRIP_REL.clone().multiplyScalar(L).applyQuaternion(q);
    const com = aW.clone().sub(grip).add(COM_REL.clone().multiplyScalar(L).applyQuaternion(q));
    return { com, q };
  }
  // Stuck orientation: edge into the picture and slightly down, handle sloping toward the viewer.
  function stuckQuat(yaw, roll) {
    const psi = 0.5;
    const s = Math.sin(psi), c = Math.cos(psi);
    const base = new Quaternion().setFromRotationMatrix(new Matrix4().makeBasis(new Vector3(0, -s, -c), new Vector3(0, c, -s), new Vector3(1, 0, 0)));
    const qy = new Quaternion().setFromAxisAngle(new Vector3(0, 1, 0), yaw);
    const qz = new Quaternion().setFromAxisAngle(new Vector3(0, 0, 1), roll);
    return qy.multiply(qz).multiply(base);
  }

  function ensureHeld(kind) {
    if (held && held.kind === kind) return held;
    clearHeld();
    const root = kind === 'axe' ? buildAxe((() => { const m = axeMats(); return m; })(), false) : buildTomato(false);
    if (kind === 'axe') root.userData.mats = null;
    root.scale.setScalar(kind === 'axe' ? L : L * 0.26);
    scene.add(root);
    const s = ptr.fine ? { x: ptr.x + 100, y: ptr.y + 150 } : { x: W * 0.58, y: H - 14 };
    held = { kind, root, ax: s.x, ay: s.y };
    return held;
  }
  function freeMats(root) {
    root.traverse((m) => { if (m.material && m.material.dispose) m.material.dispose(); });
  }
  function clearHeld() {
    if (!held) return;
    scene.remove(held.root);
    freeMats(held.root);
    held = null;
  }
  function anchorFor(kind) {
    if (ptr.fine) {
      const ox = kind === 'axe' ? 110 : 80, oy = kind === 'axe' ? 160 : 120;
      return { x: Math.min(W - 40, Math.max(40, ptr.x + ox)), y: Math.min(H + 10, ptr.y + oy), tx: ptr.x, ty: ptr.y };
    }
    const f = faceInfo();
    return { x: W * 0.56, y: H - 8, tx: f.cx, ty: f.cy };
  }

  // ---- throwing
  function hitPoint(cx, cy, f) {
    const dx = cx - f.cx, dy = cy - f.cy, d = Math.hypot(dx, dy);
    const lim = f.r * 0.8;
    if (d <= lim) return { x: cx, y: cy };
    const k = (f.r * (0.45 + Math.random() * 0.25)) / (d || 1);
    return { x: f.cx + dx * k, y: f.cy + dy * k };
  }

  function throwAt(kind, cx, cy, done) {
    const f = faceInfo();
    const hit = hitPoint(cx, cy, f);
    const h = ensureHeld(kind);
    const a = anchorFor(kind);
    const p0 = heldPose(kind, h.ax, h.ay, a.tx, a.ty);
    const sideSign = hit.x >= f.cx ? -1 : 1;
    const yaw = sideSign * (0.95 + Math.random() * 0.2);
    const rollZ = (Math.random() - 0.5) * 0.2;
    const qFinal = kind === 'axe' ? stuckQuat(yaw, rollZ) : new Quaternion().setFromAxisAngle(new Vector3(0.3, 1, 0).normalize(), Math.random() * 3);
    const hitW = toWorld(hit.x, hit.y, kind === 'axe' ? -0.02 * L : L * 0.15);
    const comEnd = kind === 'axe' ? hitW.clone().add(COM_REL.clone().multiplyScalar(L).applyQuaternion(qFinal)) : hitW;
    const dist = p0.com.distanceTo(comEnd);
    const wind = reduced ? 0 : 150;
    const dur = reduced ? 0 : Math.round(500 + Math.min(180, dist * 0.12));
    const wOff = new Vector3(0, -0.2 * L, 0.45 * L);
    const qW = new Quaternion().setFromAxisAngle(X_AXIS, 0.55).multiply(p0.q);
    const turns = kind === 'axe' ? 2 : 1;
    const ghosts = [];
    if (kind === 'axe' && !reduced) {
      for (let i = 0; i < GHOST_OP.length; i++) {
        const g = buildAxe(null, true);
        g.scale.setScalar(L);
        g.visible = false;
        g.children[0].children.forEach((m) => { m.material = m.material === ghostSteel ? ghostSteel.clone() : ghostWood.clone(); m.material.opacity = GHOST_OP[i]; });
        scene.add(g);
        ghosts.push(g);
      }
    }
    const fl = {
      kind, obj: { kind, root: h.root }, ghosts, mats: null,
      t0: performance.now(), wind, dur, p0, qW, wOff, comEnd, qFinal, turns, hit, hitW, f, done,
      arc: Math.min(60, dist * 0.06)
    };
    h.root.userData.keep = true;
    held = null;
    flights.push(fl);
    reticle.hidden = true;
    if (reduced) { land(fl); flights.splice(flights.indexOf(fl), 1); }
    kick();
  }

  function flightPose(fl, el) {
    const out = { com: new Vector3(), q: new Quaternion() };
    if (el < fl.wind) {
      const u = el / fl.wind, e = 1 - (1 - u) * (1 - u);
      out.com.copy(fl.p0.com).addScaledVector(fl.wOff, e);
      out.q.setFromAxisAngle(X_AXIS, 0.55 * e).multiply(fl.p0.q);
      return out;
    }
    const t = Math.min(1, (el - fl.wind) / fl.dur);
    const start = fl.p0.com.clone().add(fl.wOff);
    out.com.copy(start).lerp(fl.comEnd, t);
    out.com.y += fl.arc * Math.sin(Math.PI * t);
    const mid = fl.qW.clone().slerp(fl.qFinal, smooth(t));
    out.q.setFromAxisAngle(X_AXIS, TAU * fl.turns * (1 - t)).multiply(mid);
    return out;
  }

  function land(fl) {
    const f = faceInfo();
    const hit = fl.hit;
    const off = { x: hit.x - f.cx, y: hit.y - f.cy };
    const dx = hit.x - (fl.p0 ? W * 0.5 : 0), dir = new Vector2((hit.x - f.cx) * 0.02, -0.4).normalize();
    if (fl.kind === 'axe') {
      fl.obj.root.userData.keep = true;
      stuck.push({ kind: 'axe', root: fl.obj.root, off, q: fl.qFinal, born: performance.now(), life: 7600, shake: !reduced });
      while (stuck.length > 8) { const o = stuck.shift(); scene.remove(o.root); freeMats(o.root); }
      impactFx('axe', hit, f, dir);
    } else {
      scene.remove(fl.obj.root);
      freeMats(fl.obj.root);
      impactFx('tomato', hit, f, dir);
    }
    if (fl.done) fl.done();
  }

  // ---- impact effects on the page and in the scene
  function crack(lx, ly, w, h) {
    const ns = 'http://www.w3.org/2000/svg';
    const svg = document.createElementNS(ns, 'svg');
    svg.setAttribute('viewBox', '0 0 ' + w + ' ' + h);
    svg.setAttribute('class', 'tip-cracks');
    const dent = document.createElementNS(ns, 'circle');
    dent.setAttribute('cx', lx); dent.setAttribute('cy', ly); dent.setAttribute('r', 7);
    dent.setAttribute('class', 'tip-dent');
    svg.appendChild(dent);
    const n = 8 + Math.floor(Math.random() * 3);
    const add = (pts, cls) => {
      const p = document.createElementNS(ns, 'polyline');
      p.setAttribute('points', pts);
      p.setAttribute('class', cls);
      svg.appendChild(p);
    };
    for (let i = 0; i < n; i++) {
      const ang = (i / n) * TAU + (Math.random() - 0.5) * 0.4;
      const len = Math.min(w, h) * (0.26 + Math.random() * 0.42);
      let pts = lx.toFixed(1) + ',' + ly.toFixed(1);
      const steps = 3 + Math.floor(Math.random() * 3);
      let ang2 = ang;
      for (let s = 1; s <= steps; s++) {
        ang2 += (Math.random() - 0.5) * 0.55;
        const t = s / steps;
        const x = lx + Math.cos(ang2) * len * t, y = ly + Math.sin(ang2) * len * t;
        pts += ' ' + x.toFixed(1) + ',' + y.toFixed(1);
        if (s === 2 && Math.random() > 0.35) {
          const bx = x + Math.cos(ang2 + 0.9) * len * 0.28, by = y + Math.sin(ang2 + 0.9) * len * 0.28;
          add(x.toFixed(1) + ',' + y.toFixed(1) + ' ' + bx.toFixed(1) + ',' + by.toFixed(1), 'tip-crack');
        }
      }
      add(pts, 'tip-crack');
      add(pts, 'tip-crack tip-crack-hi');
    }
    layer.appendChild(svg);
    return svg;
  }
  function splat(lx, ly) {
    const c = document.createElement('canvas');
    c.width = 120; c.height = 120;
    c.className = 'tip-splat-c';
    const g = c.getContext('2d');
    const blob = (x, y, r, col) => { g.fillStyle = col; g.beginPath(); g.arc(x, y, r, 0, TAU); g.fill(); };
    g.translate(60, 60);
    for (let i = 0; i < 22; i++) {
      const a = Math.random() * TAU, d = Math.random() * 30;
      blob(Math.cos(a) * d, Math.sin(a) * d, 4 + Math.random() * 11, i % 3 ? '#b8231a' : '#d63a2a');
    }
    blob(0, 0, 17, '#c42a1e');
    for (let i = 0; i < 7; i++) {
      const a = Math.random() * TAU, d = 26 + Math.random() * 22;
      blob(Math.cos(a) * d, Math.sin(a) * d, 1.5 + Math.random() * 3, '#a81f17');
    }
    g.fillStyle = '#e8c15a';
    for (let i = 0; i < 6; i++) { g.beginPath(); g.ellipse((Math.random() - 0.5) * 30, (Math.random() - 0.5) * 30, 2.2, 1.3, Math.random() * 3, 0, TAU); g.fill(); }
    g.fillStyle = '#b8231a';
    for (let i = 0; i < 3; i++) {
      const x = (Math.random() - 0.5) * 30, len = 22 + Math.random() * 26;
      g.fillRect(x - 2, 6, 4, len);
      blob(x, 6 + len, 3.4, '#b8231a');
    }
    c.style.left = lx + 'px';
    c.style.top = ly + 'px';
    layer.appendChild(c);
    return c;
  }
  const marks = [];
  function fade(el, wait) {
    marks.push({ el, born: performance.now(), wait });
    kick();
  }
  function impactFx(kind, hit, f, dir) {
    const lx = hit.x - f.l, ly = hit.y - f.t;
    const flash = document.createElement('span');
    flash.className = 'tip-flash';
    flash.style.left = lx + 'px';
    flash.style.top = ly + 'px';
    layer.appendChild(flash);
    window.setTimeout(() => flash.remove(), 300);
    if (kind === 'axe') fade(crack(lx, ly, f.w, f.h), 6200);
    else fade(splat(lx, ly), 5200);
    if (!reduced) {
      face.style.setProperty('--jx', (dir.x * 9).toFixed(1) + 'px');
      face.style.setProperty('--jy', (dir.y * 9).toFixed(1) + 'px');
      face.classList.remove('is-hit');
      void face.offsetWidth;
      face.classList.add('is-hit');
      const hall = document.querySelector('.hall') || document.body;
      hall.classList.remove('tip-quake');
      void hall.offsetWidth;
      hall.classList.add('tip-quake');
      window.setTimeout(() => hall.classList.remove('tip-quake'), 320);
    }
    burst(kind, hit, f);
  }

  let faceTex = null;
  function burst(kind, hit, f) {
    if (reduced) return;
    const n = kind === 'axe' ? 7 : 16;
    if (kind === 'axe' && !faceTex && faceImg && faceImg.complete && faceImg.naturalWidth) {
      faceTex = new Texture(faceImg);
      faceTex.colorSpace = SRGBColorSpace;
      faceTex.needsUpdate = true;
    }
    for (let i = 0; i < n; i++) {
      let mesh;
      const a = Math.random() * TAU;
      if (kind === 'axe') {
        const rad = 5 + Math.random() * 9;
        const cxs = hit.x + Math.cos(a) * (6 + Math.random() * 14), cys = hit.y + Math.sin(a) * (6 + Math.random() * 14);
        const v = [], uv = [];
        const a0 = Math.random() * TAU;
        for (let k = 0; k < 3; k++) {
          const ang = a0 + k * 2.1 + Math.random() * 0.5, rr = rad * (0.6 + Math.random() * 0.6);
          const vx = Math.cos(ang) * rr, vy = Math.sin(ang) * rr;
          v.push(vx, -vy, 0);
          uv.push((cxs + vx - f.l) / f.w, 1 - (cys + vy - f.t) / f.h);
        }
        const g = new BufferGeometry();
        g.setAttribute('position', new Float32BufferAttribute(v, 3));
        g.setAttribute('uv', new Float32BufferAttribute(uv, 2));
        g.computeVertexNormals();
        const mat = faceTex ? new MeshBasicMaterial({ map: faceTex, side: DoubleSide, transparent: true }) : new MeshBasicMaterial({ color: 0xcdb8c8, side: DoubleSide, transparent: true });
        mesh = new Mesh(g, mat);
        toWorld(cxs, cys, 3, mesh.position);
      } else {
        const r = 1.6 + Math.random() * 3.6;
        mesh = new Mesh(geo.drop, new MeshBasicMaterial({ color: i % 4 ? 0xb8231a : 0xe05040, transparent: true }));
        mesh.scale.setScalar(r);
        toWorld(hit.x + Math.cos(a) * 4, hit.y + Math.sin(a) * 4, 6, mesh.position);
      }
      const sp = (kind === 'axe' ? 70 : 90) + Math.random() * 170;
      fx.push({
        mesh, born: performance.now(), life: 650 + Math.random() * 250,
        v: new Vector3(Math.cos(a) * sp * 0.5, Math.sin(a) * sp * -0.5 + 50, 30 + Math.random() * 90),
        w: new Vector3(Math.random() * 8, Math.random() * 8, Math.random() * 8), own: true
      });
      scene.add(mesh);
    }
  }

  // ---- loop
  function kick() {
    canvas.style.display = 'block';
    if (!raf) { lastT = performance.now(); raf = window.requestAnimationFrame(tick); }
  }
  function tick() {
    raf = 0;
    const now = performance.now();
    const dt = Math.min(0.05, Math.max(0.001, (now - lastT) / 1000));
    lastT = now;
    let active = false;

    if (held) {
      active = true;
      const a = anchorFor(held.kind);
      const k = 1 - Math.pow(0.0008, dt);
      held.ax += (a.x - held.ax) * k;
      held.ay += (a.y + Math.sin(now / 520) * 3 - held.ay) * k;
      const p = heldPose(held.kind, held.ax, held.ay, a.tx, a.ty);
      place(held, p.com, p.q);
      if (ptr.fine) {
        reticle.hidden = false;
        reticle.style.transform = 'translate(' + (ptr.x - 14) + 'px,' + (ptr.y - 14) + 'px)';
      }
    }

    for (let i = flights.length - 1; i >= 0; i--) {
      const fl = flights[i];
      active = true;
      const el = now - fl.t0;
      const p = flightPose(fl, el);
      place(fl.obj, p.com, p.q);
      const total = fl.wind + fl.dur;
      if (fl.kind === 'tomato') {
        const t = Math.max(0, (el - fl.wind) / fl.dur);
        fl.obj.root.scale.set(L * 0.26, L * 0.26, L * 0.26);
      }
      for (let g = 0; g < fl.ghosts.length; g++) {
        const gp = flightPose(fl, Math.max(0, el - (g + 1) * GHOST_DT));
        const gh = fl.ghosts[g];
        gh.visible = el > fl.wind + 8 && el < total;
        gh.quaternion.copy(gp.q);
        gh.position.copy(gp.com).sub(COM_REL.clone().multiplyScalar(L).applyQuaternion(gp.q));
      }
      if (el >= total) {
        flights.splice(i, 1);
        fl.ghosts.forEach((g) => { scene.remove(g); g.children[0].children.forEach((m) => m.material.dispose()); });
        if (fl.kind === 'axe') {
          place(fl.obj, fl.comEnd, fl.qFinal);
          fl.obj.root.userData.mats = null;
        }
        land(fl);
      }
    }

    if (stuck.length) {
      const f = faceInfo();
      for (let i = stuck.length - 1; i >= 0; i--) {
        const s = stuck[i];
        active = true;
        const age = now - s.born;
        const sx = f.cx + s.off.x, sy = f.cy + s.off.y;
        const pivot = toWorld(sx, sy, -0.02 * L);
        let q = s.q;
        if (s.shake && age < 900) {
          const amp = 0.16 * Math.exp(-age / 150) * Math.sin(age * 0.045);
          q = new Quaternion().setFromAxisAngle(X_AXIS, amp).multiply(s.q);
        }
        s.root.quaternion.copy(q);
        s.root.position.copy(pivot);
        const fadeStart = s.life - 1300;
        if (age > fadeStart) {
          const o = Math.max(0, 1 - (age - fadeStart) / 1300);
          s.root.traverse((m) => { if (m.material) { m.material.transparent = true; m.material.opacity = o; } });
        }
        s.root.visible = sy > -300 && sy < H + 300;
        if (age >= s.life) {
          stuck.splice(i, 1);
          scene.remove(s.root);
          s.root.traverse((m) => { if (m.material && m.material.dispose) m.material.dispose(); });
        }
      }
    }

    for (let i = marks.length - 1; i >= 0; i--) {
      const m = marks[i], age = now - m.born;
      active = true;
      if (age > m.wait && !m.fading) { m.fading = true; m.el.classList.add('is-fading'); }
      if (age > m.wait + 1400) { m.el.remove(); marks.splice(i, 1); }
    }

    for (let i = fx.length - 1; i >= 0; i--) {
      const p = fx[i];
      active = true;
      const age = now - p.born;
      p.v.y -= 900 * dt;
      p.mesh.position.addScaledVector(p.v, dt);
      p.mesh.rotation.x += p.w.x * dt; p.mesh.rotation.y += p.w.y * dt; p.mesh.rotation.z += p.w.z * dt;
      const o = Math.max(0, 1 - Math.max(0, age - p.life * 0.5) / (p.life * 0.5));
      p.mesh.material.opacity = o;
      if (age >= p.life) {
        scene.remove(p.mesh);
        if (p.mesh.geometry !== geo.drop) p.mesh.geometry.dispose();
        p.mesh.material.dispose();
        fx.splice(i, 1);
      }
    }

    renderer.render(scene, cam);
    if (active) raf = window.requestAnimationFrame(tick);
    else { canvas.style.display = 'none'; reticle.hidden = true; }
  }

  // ---- API for site.js
  return {
    arm(kind, x, y, fine) {
      ptr.fine = fine !== false;
      if (x != null) { ptr.x = x; ptr.y = y; ptr.has = true; }
      ensureHeld(kind);
      if (held) { const a = anchorFor(kind); held.ax = a.x; held.ay = a.y; }
      kick();
    },
    disarm() {
      clearHeld();
      reticle.hidden = true;
      kick();
    },
    move(x, y) { ptr.x = x; ptr.y = y; ptr.has = true; },
    throwAt,
    busy() { return flights.length > 0; }
  };
}

export function create(opts) {
  try {
    return build(opts);
  } catch (error) {
    if (window.console) console.warn('3D throw unavailable', error);
    document.querySelectorAll('canvas.tip3d, .tip-reticle').forEach((n) => n.remove());
    return null;
  }
}
