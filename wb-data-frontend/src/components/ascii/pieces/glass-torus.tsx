"use client";
// AsciiUI · Glass torus · https://asciiui.site/animations/glass-torus
// MIT licence. Free for personal and commercial use. No credit needed.

import { useEffect, useMemo, useRef } from "react";
import { AsciiStage, pieceStage, type FieldContext, type PieceProps } from "../runtime/ascii-stage";

export const meta = {
  slug: "glass-torus",
  name: "Glass torus",
  job: "Hero backgrounds",
  use: "A glass ring with an orange glow inside turns slowly over silk",
  description: "A soft, premium scene in fine, colourful glyphs on peach. A thick glass ring, raymarched in the glyph grid, turns slowly in the air: its rim catches the light, orange glows deep inside the tube and its waist swells and thins as it turns. Below it a pool of orange light lies on folds of silk that ripple slowly, a thin arc sweeps across the sky and dust drifts. The ring leans towards your pointer. The left side stays calm for your headline.",
  tags: ["3d", "glass", "torus", "abstract", "studio", "technology", "light", "warm", "colourful", "hero"],
  aspect: "16 / 9",
  defaultPreset: "trueColour",
  posterT: 4,
  fps: 60,
  layers: ["Scene"],
} as const;

/** A rectangle in % of the stage (0 to 100). */
export type SafeArea = { x: number; y: number; w: number; h: number };

export type GlassTorusProps = PieceProps & {
  /** How fast the ring turns, 0 to 2. */
  spin?: number;
  /** How strong the orange glow is, 0 to 2. */
  glow?: number;
  /** The paper behind the glyphs. Pass transparent to draw on your own page instead. */
  paperColor?: string;
  /** Where your headline sits, in % of the stage: glyphs there thin out and dim so text over them stays readable. */
  safeArea?: SafeArea;
  ariaLabel?: string;
};

export const defaults = { spin: 1, glow: 1, paperColor: "#F6ECE6" };

type Live = GlassTorusProps & typeof defaults;
type RGB = readonly number[];
const hex = (h: string): RGB => { const m = /^#?([0-9a-f]{6})$/i.exec(h)?.[1] ?? "888888"; return [0, 2, 4].map((k) => parseInt(m.slice(k, k + 2), 16)); };
const mixc = (a: RGB, b: RGB, k: number): RGB => [a[0] + (b[0] - a[0]) * k, a[1] + (b[1] - a[1]) * k, a[2] + (b[2] - a[2]) * k];
const sst = (a: number, b: number, x: number) => { const k = Math.min(1, Math.max(0, (x - a) / (b - a))); return k * k * (3 - 2 * k); };

const SW = 16 / 9, OX = 1.1, OY = 0.45, BIG = 0.2, TUBE = 0.095;
const RAMP = { style: "classic", chars: " .:;+*o%#@" } as const;
const C = {
  paper: hex("#D8B8A8"), silk: hex("#E2C6B6"), silkLo: hex("#B88E7C"), arc: hex("#E6CFC2"),
  glass: hex("#D8AE98"), rim: hex("#8A5E4C"), orange: hex("#F07418"), amber: hex("#F8A63C"), deep: hex("#C84A0C"), white: hex("#FFFFFF"),
};

/** The ring's rotation, kept outside so the march and the normal agree. */
const ROT = { a: 0, b: 0, c: 0, ca: 1, sa: 0, cb: 1, sb: 0, cc: 1, sc: 0, t: 0 };
const P = [0, 0, 0];
/** Turn a point from the scene into the ring's own space. */
function toRing(x: number, y: number, z: number) {
  // About z (lean), then x (tilt), then y (spin).
  let x1 = x * ROT.cc - y * ROT.sc, y1 = x * ROT.sc + y * ROT.cc, z1 = z;
  const y2 = y1 * ROT.ca - z1 * ROT.sa, z2 = y1 * ROT.sa + z1 * ROT.ca; y1 = y2; z1 = z2;
  const x3 = x1 * ROT.cb + z1 * ROT.sb, z3 = -x1 * ROT.sb + z1 * ROT.cb; x1 = x3; z1 = z3;
  P[0] = x1; P[1] = y1; P[2] = z1;
}
/** A torus whose tube swells and thins around the ring as it turns. */
function sdf(x: number, y: number, z: number) {
  toRing(x, y, z);
  const th = Math.atan2(P[2], P[0]), q = Math.hypot(P[0], P[2]) - BIG;
  const tube = TUBE * (1 + 0.32 * Math.sin(2 * th + ROT.t * 0.6) + 0.12 * Math.sin(3 * th - ROT.t * 0.4));
  return Math.hypot(q, P[1]) - tube;
}

function veilOf(sa: SafeArea | undefined, cols: number, rows: number, out: Float32Array) {
  out.fill(0);
  if (!sa) return;
  const x0 = sa.x / 100, x1 = (sa.x + sa.w) / 100, y0 = sa.y / 100, y1 = (sa.y + sa.h) / 100, e = 0.06;
  for (let y = 0, i = 0; y < rows; y++) {
    const ny = (y + 0.5) / rows, vy = Math.min(Math.max(0, (ny - y0 + e) / e), Math.max(0, (y1 + e - ny) / e), 1);
    for (let x = 0; x < cols; x++, i++) {
      const nx = (x + 0.5) / cols;
      out[i] = vy * Math.min(Math.max(0, (nx - x0 + e) / e), Math.max(0, (x1 + e - nx) / e), 1);
    }
  }
}

function createField() {
  let key = "", veil = new Float32Array(0), cx = new Float32Array(0), cy = new Float32Array(0), angle = 0, leanX = 0, leanY = 0;

  return (c: FieldContext, o: Live) => {
    const { cols, rows, aspect, t, dt, lum, r, g, b, alpha, layer, depth, pointer, paper } = c;
    c.trueColour = true;
    const w = aspect * (cols / rows), k = Math.min(SW / w, 1.6), spin = c.clamp(o.spin, 0, 2), glow = c.clamp(o.glow, 0, 2);
    const kk = `${cols}x${rows}|${JSON.stringify(o.safeArea ?? null)}`;
    if (kk !== key) { key = kk; veil = new Float32Array(cols * rows); veilOf(o.safeArea, cols, rows, veil); cx = new Float32Array(cols); cy = new Float32Array(rows); }
    const vw = w * k, mid = Math.min(Math.max(OX, vw / 2), SW - vw / 2);
    for (let x = 0; x < cols; x++) cx[x] = mid + (((x + 0.5) / cols) * w - w / 2) * k;
    for (let y = 0; y < rows; y++) cy[y] = 1 - (1 - (y + 0.5) / rows) * k;
    const put = (i: number, a: number, s: number, col: RGB, d = 0.5) => {
      // On a light page the pale glass and plating would fade into white: darken them a little more.
      const m = (0.9 - 0.42 * c.clamp(s)) * (paper ? 0.6 : 1);
      lum[i] = c.clamp(paper ? a * (0.62 + 0.38 * s) : a * (0.95 - 0.5 * s));
      r[i] = col[0] * m; g[i] = col[1] * m; b[i] = col[2] * m; depth[i] = d; layer[i] = 0;
    };

    // The ring turns on its own and leans towards the pointer.
    angle += dt * 0.32 * spin;
    const px = mid + (((pointer.x + 0.5) / cols) * w - w / 2) * k, py = 1 - (1 - (pointer.y + 0.5) / rows) * k;
    leanX += ((pointer.inside ? c.clamp((px - OX) * 0.8, -0.35, 0.35) : 0) - leanX) * Math.min(1, dt * 2);
    leanY += ((pointer.inside ? c.clamp((py - OY) * 0.8, -0.3, 0.3) : 0) - leanY) * Math.min(1, dt * 2);
    ROT.a = 0.9 + 0.08 * Math.sin(t * 0.3) + leanY; ROT.b = angle; ROT.c = 0.38 + leanX; ROT.t = t * spin;
    ROT.ca = Math.cos(ROT.a); ROT.sa = Math.sin(ROT.a); ROT.cb = Math.cos(ROT.b); ROT.sb = Math.sin(ROT.b); ROT.cc = Math.cos(ROT.c); ROT.sc = Math.sin(ROT.c);
    const bob = 0.012 * Math.sin(t * 0.8), pulse = glow * (0.85 + 0.15 * Math.sin(t * 1.3));

    for (let y = 0, i = 0; y < rows; y++) {
      const sy = cy[y];
      for (let x = 0; x < cols; x++, i++) {
        const sx = cx[x];
        // The glass ring, marched front to back with an orthographic camera.
        const lx = sx - OX, ly = sy - OY - bob;
        if (Math.abs(lx) < 0.4 && Math.abs(ly) < 0.4) {
          let z = -0.45, hit = false;
          for (let s = 0; s < 40; s++) { const d = sdf(lx, ly, z); if (d < 0.0015) { hit = true; break; } z += d * 0.8; if (z > 0.45) break; }
          if (hit) {
            const e = 0.002, d0 = sdf(lx, ly, z);
            let nx = sdf(lx + e, ly, z) - d0, ny = sdf(lx, ly + e, z) - d0, nz = sdf(lx, ly, z + e) - d0;
            const nl = Math.hypot(nx, ny, nz) || 1; nx /= nl; ny /= nl; nz /= nl;
            toRing(lx, ly, z);
            // How much this point faces the hole: the inside of the tube holds the orange.
            const th = Math.atan2(P[2], P[0]), tcx = BIG * Math.cos(th), tcz = BIG * Math.sin(th), ox = P[0] - tcx, oz = P[2] - tcz, ol = Math.hypot(ox, P[1], oz) || 1;
            const inner = -(ox * Math.cos(th) + oz * Math.sin(th)) / ol, under = P[1] / ol;
            const facing = Math.abs(nz), fres = (1 - facing) ** 2.2;
            const spec = Math.exp(-(((nx + 0.35) ** 2 + (ny + 0.55) ** 2) / 0.02)) + 0.6 * Math.exp(-(((nx - 0.5) ** 2 + (ny - 0.1) ** 2) / 0.01));
            const core = Math.min(1, pulse * (sst(-0.5, 0.7, inner) * 1.1 + 0.4 * sst(0, 1, under)) * (0.6 + 0.4 * facing));
            if (spec > 0.45) { put(i, 0.25, 0, C.white, 0.2); continue; }
            if (fres > 0.4) { put(i, 0.95, 0.55, C.rim, 0.2); continue; }
            const col = mixc(mixc(C.glass, C.amber, Math.min(1, core * 1.3)), C.deep, sst(0.6, 1, core) * 0.6);
            put(i, 0.5 + 0.5 * core + 0.3 * fres, 0.15 + 0.3 * fres + 0.2 * sst(0.7, 1, core) - 0.1 * core, col, 0.2);
            continue;
          }
        }
        // The pool of orange light on the silk under the ring.
        const pool = Math.exp(-(((sx - OX) / 0.42) ** 2) - (((sy - 0.83) / 0.045) ** 2)) * pulse;
        // Folds of silk at the bottom: three slow waves, the lower ones in shadow.
        const w1 = 0.74 + 0.07 * Math.sin(sx * 1.9 + t * 0.25) - 0.1 * sst(0.6, 1.8, sx), w2 = 0.86 + 0.05 * Math.sin(sx * 2.6 - t * 0.2 + 1), w3 = 0.95 + 0.03 * Math.sin(sx * 3.4 + t * 0.3 + 2);
        if (sy > w1) {
          const band = sy > w3 ? 2 : sy > w2 ? 1 : 0, edge = Math.min(Math.abs(sy - w1), Math.abs(sy - w2), Math.abs(sy - w3));
          const fold = 0.5 + 0.5 * Math.sin((sy - w1) * 30 + sx * 2), crest = edge < 0.006 ? 1 : 0;
          if (pool > 0.12) { put(i, 0.35 + 0.6 * pool, 0.1, mixc(C.amber, C.orange, Math.min(1, pool)), 0.6); continue; }
          put(i, 0.2 + 0.1 * band + 0.1 * fold + 0.45 * crest, 0.15 + 0.2 * band + 0.3 * crest, crest ? C.silkLo : mixc(C.silk, C.silkLo, band * 0.3), 0.7);
          continue;
        }
        // The sky: a thin arc sweeping over the ring, light falling from the upper left, drifting dust.
        const arc = Math.abs(Math.hypot(sx - 1.15, sy - 1.45) - 1.32);
        if (arc < 0.0035 && sx > 0.55 && sx < 1.75) { put(i, 0.4, 0.1, C.arc, 0.9); continue; }
        const shadow = Math.exp(-(((sx - OX) / 0.3) ** 2) - (((sy - 0.79) / 0.03) ** 2));
        put(i, 0.06 + 0.06 * c.noise2(sx * 30, sy * 30) + 0.07 * sst(1.6, 0.2, Math.hypot(sx - 0.2, sy + 0.2)) + 0.35 * shadow, 0.05 + 0.3 * shadow, mixc(C.paper, C.deep, shadow * 0.4), 0.95);
      }
    }
    // Dust drifting through the light.
    for (let q = 0; q < 40; q++) {
      const sx = (c.hash(q, 1) * SW + t * 0.01 * (0.5 + c.hash(q, 2))) % SW, sy = 0.1 + 0.6 * ((c.hash(q, 3) + 0.02 * Math.sin(t * 0.5 + q)) % 1);
      const gx = Math.round((((sx - mid) / k + w / 2) / w) * cols - 0.5), gy = Math.round((1 - (1 - sy) / k) * rows - 0.5);
      if (gx >= 0 && gx < cols && gy >= 0 && gy < rows && lum[gy * cols + gx] < 0.2) put(gy * cols + gx, 0.45, 0.05, C.amber, 0.5);
    }

    if (o.safeArea) for (let i = 0, n = cols * rows; i < n; i++) { const v = veil[i]; if (v) { lum[i] *= 1 - 0.65 * v; alpha[i] = 1 - 0.72 * v; } }
  };
}

export default function GlassTorus(props: GlassTorusProps) {
  const p = { ...defaults, ...props } as Live;
  const latest = useRef(p);
  useEffect(() => { latest.current = p; });
  const field = useMemo(() => {
    const draw = createField();
    return (c: FieldContext) => draw(c, latest.current);
  }, []);
  const stage = pieceStage(p, meta.defaultPreset), own = !p.asciiStyle && (p.preset ?? meta.defaultPreset) === meta.defaultPreset;
  return (
    <div className={p.className} style={{ position: "relative", width: "100%", aspectRatio: p.className ? undefined : meta.aspect, background: p.transparent ? "transparent" : stage.background ?? p.paperColor }}>
      <AsciiStage {...stage} style={own ? RAMP : stage.style} fontSize={6} maxCols={320} field={field} posterT={meta.posterT} ariaLabel={p.ariaLabel ?? "A thick glass ring with an orange glow inside turns slowly above folds of peach silk lit orange beneath it, drawn in coloured text characters"} />
    </div>
  );
}
