export const ASCIIUI_CORE = "1.2.0";
// asciiui-core v1.2.0
// AsciiUI · AsciiUI engine · https://asciiui.site/animations
// MIT licence. Free for personal and commercial use. No credit needed.

/**
 * The AsciiUI engine, with no framework: draws an ASCII field to a <canvas> on a grid of cells.
 * ascii-stage.tsx wraps it for React; the <ascii-piece> script tag uses it on any website.
 *
 * A piece is a `field(ctx)` function called once per frame. It fills one value
 * per cell: lum (0-1), r/g/b (0-255), alpha (0-1), layer (which style draws the
 * cell) and, if it likes, depth (0 near to 1 far, which some palettes follow).
 *
 * Every style draws from one atlas: glyphs are rendered into it once, and so are
 * the shapes of the pixel styles (braille dots, halftone circles, dither squares,
 * tiles, bricks). Each frame copies atlas cells as white masks, then one
 * "source-in" pass with a one-pixel-per-cell colour map tints them all at once.
 *
 * Use it without React:
 *   const stage = createStage(canvas, (ctx) => { ctx.lum.fill(0.5); }, { palette: "amber" });
 *   stage.update({ palette: "ice" }); stage.pause(); stage.play(); stage.destroy();
 */
export type Vec3 = [number, number, number];
export type Sdf = (x: number, y: number, z: number) => number;
export type Pointer = { x: number; y: number; down: boolean; inside: boolean };

export type FieldContext = {
  /** The grid the field fills. Braille samples it at 2 × the columns and 4 × the rows of the stage. */
  cols: number; rows: number;
  /** Sample width divided by sample height. */
  aspect: number;
  /** Seconds of animated time (scaled by speed), seconds since last frame, frame number. */
  t: number; dt: number; frame: number;
  seed: number;
  /** In field cells; inside is false when the pointer is off the stage. */
  pointer: Pointer;
  /** 0 when the stage's top enters the bottom of the viewport, 1 when its bottom leaves the top. */
  scrollProgress: number;
  lum: Float32Array; r: Uint8ClampedArray; g: Uint8ClampedArray; b: Uint8ClampedArray;
  alpha: Float32Array; layer: Uint8Array;
  /** 0 near to 1 far. Palettes set to follow depth use it; cells left at -1 fall back to lum. */
  depth: Float32Array;
  /** True when the stage sits on a light background (its own, or the page's showing through). */
  paper: boolean;
  /** A field whose r/g/b are real-world colours (a photo) sets this each frame: on paper it inverts lum instead, and keeps the colours. */
  trueColour: boolean;
  /** Set true when there is nothing to show yet (media still loading): a stopped stage tries again soon. */
  pending: boolean;
  /** Seeded random numbers (mulberry32), reseeded every frame from seed and frame. */
  rand: () => number;
} & typeof helpers & ReturnType<typeof makeNoise>;

export type StageStats = { fps: number; ms: number; cols: number; rows: number; level: number };

/** A labelled leader line pinned to a point of the piece. Anchor is in field cells; "\n" starts the dimmer second line. Side: where the label sits (default: away from the nearer edge). */
export type Callout = { anchor: (ctx: FieldContext) => { x: number; y: number } | null; label: (ctx: FieldContext) => string; side?: "left" | "right" };

export type StyleName = "classic" | "detailed" | "blocks" | "braille" | "dots" | "dither" | "tiles" | "bricks" | "phosphor" | "sparse";
/** A style by name, a ramp of characters (empty to full), or a style with its own characters or dither shape. */
export type StyleSpec = StyleName | string | { style: StyleName; chars?: string; shape?: "square" | "block" };
export type PaletteName = keyof typeof PALETTES;
/** A palette by name, colour stops across lum, or stops across depth. */
export type PaletteSpec = PaletteName | string[] | { stops: string[]; by: "lum" | "depth" };

export type AsciiStageProps = {
  field: (ctx: FieldContext) => void;
  /** One style, or a list picked by ctx.layer (layer 0 uses the first). */
  style?: StyleSpec | StyleSpec[];
  /** Default "source": the field's own colours. */
  palette?: PaletteSpec;
  /** One brand colour for every cell; overrides the palette. */
  colour?: string;
  /**
   * Painted behind the glyphs (a CSS colour). Leave out, or "transparent", to draw on the page itself.
   * On a light background (yours, or the page's when it shows through) the glyphs are flipped to dark ink of the
   * same contrast, and glow, scanlines and grain turn off: they look muddy on paper. Dark glyphs on a dark page flip too.
   */
  background?: string;
  /** "multiply" blends the glyphs into what is under them, like ink on paper (the Printed page preset). */
  blend?: "normal" | "multiply";
  cols?: "auto" | number;
  /** Used when cols is "auto": cell width = fontSize × 0.6 + letterSpacing, kept between minCols and maxCols. */
  fontSize?: number; minCols?: number; maxCols?: number;
  /** Glyph font family. Defaults to the page's --ascii-font. */
  font?: string;
  /** Cell width ÷ height. Defaults to 0.55 for glyphs, 0.5 for braille, 1 for the other pixel styles. */
  cellAspect?: number; letterSpacing?: number;
  /** fps is a cap (default 30, at most 60); speed scales time. */
  fps?: number; speed?: number; paused?: boolean; seed?: number;
  /** The time drawn as a still frame for reduced motion. */
  posterT?: number;
  glow?: number; scanlines?: number; grain?: number; vignette?: number; chroma?: number;
  /** Barrel curve, like an old monitor's glass. */
  curve?: number;
  /** Glyph styles: draw | / - \ along strong edges. 0 is off, 1 catches the faintest edges. */
  outlines?: number;
  callouts?: Callout[];
  /** Show the callouts. Off by default. */
  annotate?: boolean;
  /** A running clock in the lower left, with an optional caption under it. */
  timer?: boolean; caption?: string;
  /** Show the stage's own Pause / Play button. Turn off only if the page gives its own. */
  controls?: boolean;
  /** Set false to ignore the pointer (ctx.pointer.inside stays false). */
  interactive?: boolean;
  className?: string;
  /** Describes the piece for screen readers. Leave out when it is decorative. */
  ariaLabel?: string;
  /** Let screen readers read the callouts and caption: for labels that are your content (places, notes on your video), not decoration. */
  readCallouts?: boolean;
  onStats?: (stats: StageStats) => void;
  /** Seconds to show while paused: a scrub bar sets it. */
  seek?: number;
  /** Called with the time after every drawn frame, for a clock. */
  onTime?: (t: number) => void;
};

/* ── Styles and palettes ─────────────────────────────────────────────────── */

const K = { ramp: 0, sparse: 1, braille: 2, dots: 3, dither: 4, tiles: 5, bricks: 6 };
const CLASSIC = " .:-=+*#%@";
// 70 characters in mixed case. The atlas measures each one's ink and sorts them, so the order here does not matter.
const DETAILED = " .'-,_:~!i|l1I/\\rt+=?*fjcvxznuoeaskhdbpqgyLJTCYFZUXOQ0mwAEPHVRB8NM#W%&@";

export const STYLES: Record<StyleName, { label: string; kind: keyof typeof K; chars?: string; aspect?: number; defaults?: Partial<AsciiStageProps> }> = {
  classic: { label: "Classic", kind: "ramp", chars: CLASSIC },
  detailed: { label: "Detailed", kind: "ramp", chars: DETAILED },
  blocks: { label: "Blocks", kind: "ramp", chars: " ░▒▓█" },
  braille: { label: "Braille", kind: "braille", aspect: 0.5 },
  dots: { label: "Round dots", kind: "dots", aspect: 1 },
  dither: { label: "Dither", kind: "dither", aspect: 1 },
  tiles: { label: "Tiles", kind: "tiles", aspect: 1 },
  bricks: { label: "Bricks", kind: "bricks", aspect: 1 },
  phosphor: { label: "Phosphor", kind: "ramp", chars: CLASSIC, defaults: { palette: "phosphor", scanlines: 0.5, glow: 0.6, curve: 0.35 } },
  sparse: { label: "Sparse", kind: "sparse", chars: CLASSIC },
};

/** Stops run from lum 0 to lum 1. "source" keeps the field's own colours. */
export const PALETTES = {
  source: [] as string[],
  mono: ["#6f6c66", "#F4F1EA"],
  amber: ["#FFB547"],
  phosphor: ["#33FF66"],
  ice: ["#3B6CFF", "#9EE7FF"],
  bloom: ["#7A5CFF", "#FF7AC8"],
};
// Bricks snap every colour to these 16.
const BRICK = ["#161616", "#f2efe6", "#9d9b96", "#55575b", "#c9372c", "#e8832a", "#f2c53d", "#4f9a4c", "#226b45", "#1f5fa8", "#7aa7d6", "#8f5530", "#e2b98d", "#8b3d7f", "#ee9ab8", "#2d2a4a"];

const SPARSE_CUT = 0.32;
// Braille: which of a cell's 2 × 4 samples lights at which level, and where each Unicode dot bit sits.
const BRAILLE_ORDER = [0, 2, 4, 6, 3, 1, 7, 5];
const BRAILLE_DOTS = [[0, 0], [0, 1], [0, 2], [1, 0], [1, 1], [1, 2], [0, 3], [1, 3]];
const BAYER = (() => {
  let m = [0];
  for (let s = 1; s < 8; s *= 2) {
    const n: number[] = [];
    for (let y = 0; y < 2 * s; y++) for (let x = 0; x < 2 * s; x++) n.push(4 * m[(y % s) * s + (x % s)] + [0, 2, 3, 1][(y >= s ? 2 : 0) + (x >= s ? 1 : 0)]);
    m = n;
  }
  return Float32Array.from(m, (v) => (v + 0.5) / 64);
})();

/* ── Presets: style, palette and finishing in one object ────────────────── */

/** The parts of a look a preset sets. Spread one onto a stage: `<AsciiStage {...PRESETS.amber.props} field={…} />`. */
export type PresetProps = Pick<
  AsciiStageProps,
  "style" | "palette" | "colour" | "background" | "blend" | "glow" | "scanlines" | "grain" | "vignette" | "chroma" | "curve" | "outlines" | "annotate" | "timer"
>;
// Every finishing pass is named in each preset, so switching presets never leaves one behind.
const none = { glow: 0, scanlines: 0, grain: 0, vignette: 0, chroma: 0, curve: 0, outlines: 0, background: undefined, blend: undefined, colour: undefined, annotate: false, timer: false };
export const PRESETS = {
  signal: { name: "Signal", props: { ...none, style: "classic", palette: "source", outlines: 0.45, glow: 0.35, vignette: 0.3 } },
  mono: { name: "Mono", props: { ...none, style: "classic", palette: "mono" } },
  oldMonitor: { name: "Old monitor", props: { ...none, style: "phosphor", palette: "phosphor", scanlines: 0.5, glow: 0.6, curve: 0.35, vignette: 0.45, grain: 0.12 } },
  amber: { name: "Amber", props: { ...none, style: "classic", palette: "amber", glow: 0.5, scanlines: 0.25, vignette: 0.3 } },
  digitalRain: { name: "Digital rain", props: { ...none, style: { style: "sparse", chars: " .:+01" }, palette: "phosphor", glow: 0.7, chroma: 0.15 } },
  // Dark ink straight on the page, in halftone dots, multiplied into whatever is under it. For light pages.
  printedPage: { name: "Printed page", props: { ...none, style: "dots", colour: "#1C1B19", background: "transparent", blend: "multiply" } },
  halftone: { name: "Halftone", props: { ...none, style: "dots", palette: "source", vignette: 0.25 } },
  trueColour: { name: "True colour", props: { ...none, style: "detailed", palette: "source", glow: 0.3 } },
  brickMosaic: { name: "Brick mosaic", props: { ...none, style: "bricks", palette: "source" } },
  specimen: { name: "Specimen", props: { ...none, style: "detailed", palette: { stops: ["#FFFFFF", "#9EE7FF", "#FF7AC8", "#7A5CFF"], by: "depth" }, glow: 0.5, annotate: true, timer: true } },
} satisfies Record<string, { name: string; props: PresetProps }>;
export type PresetName = keyof typeof PRESETS;

/** Props every piece takes, on top of its own content props. */
export type PieceProps = {
  preset?: PresetName;
  /** Overrides the preset's palette. */
  palette?: PaletteSpec;
  /** One brand colour for every cell. */
  color?: string;
  speed?: number; paused?: boolean;
  /** Follow the pointer (and a finger on touch). Default true. */
  interactive?: boolean;
  className?: string;
  /** Cells across. "auto" (default) fits the width: about 80 on a phone, up to 180 on a wide screen. */
  cols?: "auto" | number;
  /** Frame rate and timing, for diagnostics. */
  onStats?: (s: StageStats) => void;
  /** Override the preset's look: the glyph style, the glyph font, extra space between cells and the finishing passes. */
  asciiStyle?: StyleSpec; glyphFont?: string; letterSpacing?: number; glow?: number; scanlines?: number; grain?: number;
  /** Draw no background: the page shows through. On a light page the glyphs turn to dark ink by themselves. */
  transparent?: boolean;
  /** Show the stage's own Pause / Play button. Turn off only if the page gives its own. */
  controls?: boolean;
  /** While paused, show this time; and a clock. For a play bar. */
  seek?: number; onTime?: (t: number) => void;
};

/** A piece's shared props as stage props: the preset's look, then the palette and colour on top. */
export function pieceStage(p: PieceProps, fallback: PresetName): Omit<AsciiStageProps, "field"> {
  const look: PresetProps = (PRESETS[p.preset ?? fallback] ?? PRESETS[fallback]).props;
  return {
    ...look, background: p.transparent ? "transparent" : look.background, palette: p.palette ?? look.palette, colour: p.color ?? look.colour, speed: p.speed, paused: p.paused,
    style: p.asciiStyle ?? look.style, font: p.glyphFont, letterSpacing: p.letterSpacing,
    glow: p.glow ?? look.glow, scanlines: p.scanlines ?? look.scanlines, grain: p.grain ?? look.grain,
    interactive: p.interactive, controls: p.controls, onStats: p.onStats, seek: p.seek, onTime: p.onTime, cols: p.cols ?? "auto", fontSize: 9, minCols: 80, maxCols: 180, fps: 60,
  };
}
/** Ease in and out (cubic), for motion with weight. */
export const ease = (k: number) => (k < 0.5 ? 4 * k * k * k : 1 - (-2 * k + 2) ** 3 / 2);

/* ── Maths helpers (allocation free where it matters) ───────────────────── */

const clamp = (v: number, lo = 0, hi = 1) => (v < lo ? lo : v > hi ? hi : v);
const mix = (a: number, b: number, k: number) => a + (b - a) * k;
const smoothstep = (e0: number, e1: number, v: number) => { const k = clamp((v - e0) / (e1 - e0)); return k * k * (3 - 2 * k); };

function mulberry32(a: number) {
  return () => { a = (a + 0x6d2b79f5) | 0; let t = Math.imul(a ^ (a >>> 15), 1 | a); t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t; return ((t ^ (t >>> 14)) >>> 0) / 4294967296; };
}
/** Stateless hash of up to three numbers to 0-1. */
const hash = (a: number, b = 0, c = 0) => {
  let h = Math.imul((a * 73856093) ^ (b * 19349663) ^ (c * 83492791), 0x9e3779b1);
  h = Math.imul(h ^ (h >>> 15), 0x85ebca6b); h ^= h >>> 13;
  return (h >>> 0) / 4294967296;
};

export const v3 = {
  add: (a: Vec3, b: Vec3, o: Vec3 = [0, 0, 0]): Vec3 => ((o[0] = a[0] + b[0]), (o[1] = a[1] + b[1]), (o[2] = a[2] + b[2]), o),
  sub: (a: Vec3, b: Vec3, o: Vec3 = [0, 0, 0]): Vec3 => ((o[0] = a[0] - b[0]), (o[1] = a[1] - b[1]), (o[2] = a[2] - b[2]), o),
  scale: (a: Vec3, s: number, o: Vec3 = [0, 0, 0]): Vec3 => ((o[0] = a[0] * s), (o[1] = a[1] * s), (o[2] = a[2] * s), o),
  dot: (a: Vec3, b: Vec3) => a[0] * b[0] + a[1] * b[1] + a[2] * b[2],
  len: (a: Vec3) => Math.sqrt(a[0] * a[0] + a[1] * a[1] + a[2] * a[2]),
  norm: (a: Vec3, o: Vec3 = [0, 0, 0]): Vec3 => v3.scale(a, 1 / (v3.len(a) || 1), o),
  cross: (a: Vec3, b: Vec3, o: Vec3 = [0, 0, 0]): Vec3 => {
    const x = a[1] * b[2] - a[2] * b[1], y = a[2] * b[0] - a[0] * b[2], z = a[0] * b[1] - a[1] * b[0];
    return ((o[0] = x), (o[1] = y), (o[2] = z), o);
  },
};

// Math.sqrt, not Math.hypot: hypot is several times slower and these run millions of times a second.
const sdSphere = (x: number, y: number, z: number, r: number) => Math.sqrt(x * x + y * y + z * z) - r;
const sdBox = (x: number, y: number, z: number, bx: number, by: number, bz: number) => {
  const qx = Math.abs(x) - bx, qy = Math.abs(y) - by, qz = Math.abs(z) - bz;
  const mx = Math.max(qx, 0), my = Math.max(qy, 0), mz = Math.max(qz, 0);
  return Math.sqrt(mx * mx + my * my + mz * mz) + Math.min(Math.max(qx, qy, qz), 0);
};
const sdTorus = (x: number, y: number, z: number, major: number, minor: number) => { const q = Math.sqrt(x * x + z * z) - major; return Math.sqrt(q * q + y * y) - minor; };
const sdCapsule = (x: number, y: number, z: number, a: Vec3, b: Vec3, r: number) => {
  const px = x - a[0], py = y - a[1], pz = z - a[2], bx = b[0] - a[0], by = b[1] - a[1], bz = b[2] - a[2];
  const h = clamp((px * bx + py * by + pz * bz) / (bx * bx + by * by + bz * bz));
  const dx = px - bx * h, dy = py - by * h, dz = pz - bz * h;
  return Math.sqrt(dx * dx + dy * dy + dz * dz) - r;
};
const opSmoothUnion = (d1: number, d2: number, k: number) => { const h = clamp(0.5 + (0.5 * (d2 - d1)) / k); return mix(d2, d1, h) - k * h * (1 - h); };
/** Distance along rd to the surface, or -1 on a miss. At most 48 steps. */
const raymarch = (ro: Vec3, rd: Vec3, sdf: Sdf, maxDist = 20) => {
  let t = 0;
  for (let i = 0; i < 48; i++) {
    const d = sdf(ro[0] + rd[0] * t, ro[1] + rd[1] * t, ro[2] + rd[2] * t);
    if (d < 0.001 * (1 + t)) return t;
    t += d;
    if (t > maxDist) break;
  }
  return -1;
};
/** Surface normal at a point, written into o. */
const normal = (sdf: Sdf, x: number, y: number, z: number, o: Vec3 = [0, 0, 0]): Vec3 => {
  const e = 0.001, a = sdf(x + e, y - e, z - e), b = sdf(x - e, y - e, z + e), c = sdf(x - e, y + e, z - e), d = sdf(x + e, y + e, z + e);
  o[0] = a - b - c + d; o[1] = -a - b + c + d; o[2] = -a + b - c + d;
  return v3.norm(o, o);
};
/** h in degrees, s and l 0-1; writes [r, g, b] 0-255 into o. */
const hsl = (h: number, s: number, l: number, o: Vec3 = [0, 0, 0]): Vec3 => {
  const k = (n: number) => (n + h / 30) % 12, a = s * Math.min(l, 1 - l);
  const f = (n: number) => 255 * (l - a * Math.max(-1, Math.min(k(n) - 3, 9 - k(n), 1)));
  return ((o[0] = f(0)), (o[1] = f(8)), (o[2] = f(4)), o);
};

const helpers = { hash, clamp, mix, smoothstep, hsl, v3, sdSphere, sdBox, sdTorus, sdCapsule, opSmoothUnion, raymarch, normal };

/** Simplex noise (after Stefan Gustavson), seeded. Both return roughly -1 to 1. */
function makeNoise(seed: number) {
  const rand = mulberry32(seed), p = new Uint8Array(512), base = Array.from({ length: 256 }, (_, i) => i);
  for (let i = 255; i > 0; i--) { const j = (rand() * (i + 1)) | 0; [base[i], base[j]] = [base[j], base[i]]; }
  for (let i = 0; i < 512; i++) p[i] = base[i & 255];
  const G = [1, 1, 0, -1, 1, 0, 1, -1, 0, -1, -1, 0, 1, 0, 1, -1, 0, 1, 1, 0, -1, -1, 0, -1, 0, 1, 1, 0, -1, 1, 0, 1, -1, 0, -1, -1];
  const corner = (x: number, y: number, z: number, gi: number, r: number) => {
    let t = r - x * x - y * y - z * z;
    if (t < 0) return 0;
    const g = (gi % 12) * 3; t *= t;
    return t * t * (G[g] * x + G[g + 1] * y + G[g + 2] * z);
  };
  const F2 = 0.5 * (Math.sqrt(3) - 1), G2 = (3 - Math.sqrt(3)) / 6;
  const noise2 = (x: number, y: number) => {
    const s = (x + y) * F2, i = Math.floor(x + s), j = Math.floor(y + s), t = (i + j) * G2;
    const x0 = x - i + t, y0 = y - j + t, i1 = x0 > y0 ? 1 : 0, j1 = 1 - i1, ii = i & 255, jj = j & 255;
    return 70 * (corner(x0, y0, 0, p[ii + p[jj]], 0.5) + corner(x0 - i1 + G2, y0 - j1 + G2, 0, p[ii + i1 + p[jj + j1]], 0.5) + corner(x0 - 1 + 2 * G2, y0 - 1 + 2 * G2, 0, p[ii + 1 + p[jj + 1]], 0.5));
  };
  const noise3 = (x: number, y: number, z: number) => {
    const s = (x + y + z) / 3, i = Math.floor(x + s), j = Math.floor(y + s), k = Math.floor(z + s), t = (i + j + k) / 6;
    const x0 = x - i + t, y0 = y - j + t, z0 = z - k + t;
    // Which of the six tetrahedra the point is in: the order of x0, y0, z0.
    const [i1, j1, k1, i2, j2, k2] =
      x0 >= y0 ? (y0 >= z0 ? [1, 0, 0, 1, 1, 0] : x0 >= z0 ? [1, 0, 0, 1, 0, 1] : [0, 0, 1, 1, 0, 1]) : y0 < z0 ? [0, 0, 1, 0, 1, 1] : x0 < z0 ? [0, 1, 0, 0, 1, 1] : [0, 1, 0, 1, 1, 0];
    const ii = i & 255, jj = j & 255, kk = k & 255;
    return 32 * (corner(x0, y0, z0, p[ii + p[jj + p[kk]]], 0.6) +
      corner(x0 - i1 + 1 / 6, y0 - j1 + 1 / 6, z0 - k1 + 1 / 6, p[ii + i1 + p[jj + j1 + p[kk + k1]]], 0.6) +
      corner(x0 - i2 + 1 / 3, y0 - j2 + 1 / 3, z0 - k2 + 1 / 3, p[ii + i2 + p[jj + j2 + p[kk + k2]]], 0.6) +
      corner(x0 - 0.5, y0 - 0.5, z0 - 0.5, p[ii + 1 + p[jj + 1 + p[kk + 1]]], 0.6));
  };
  const fbm = (x: number, y: number, z = 0, octaves = 4) => {
    let sum = 0, amp = 0.5, norm = 0;
    for (let o = 0; o < octaves; o++) { sum += amp * noise3(x, y, z); norm += amp; x *= 2; y *= 2; z *= 2; amp *= 0.5; }
    return sum / norm;
  };
  return { noise2, noise3, fbm };
}

/* ── Canvas plumbing ─────────────────────────────────────────────────────── */

type Surface = OffscreenCanvas | HTMLCanvasElement;
type Ctx2D = OffscreenCanvasRenderingContext2D | CanvasRenderingContext2D;
const surface = (w: number, h: number, read = false): [Surface, Ctx2D] => {
  const c: Surface = typeof OffscreenCanvas === "undefined" ? Object.assign(document.createElement("canvas"), { width: w, height: h }) : new OffscreenCanvas(w, h);
  return [c, c.getContext("2d", { willReadFrequently: read }) as Ctx2D];
};
/** Whether a 2D context has ctx.filter (Safari before 18 has not). A function, so TypeScript keeps both branches. */
const canFilter = (x: object): boolean => "filter" in x;
const hexToRgb = (hex: string): Vec3 => {
  const h = hex.replace("#", ""), f = h.length === 3 ? [...h].map((c) => c + c).join("") : h;
  return [0, 2, 4].map((i) => parseInt(f.slice(i, i + 2), 16) || 0) as Vec3;
};
/** sRGB (0-255) to linear light, and a 4096-step table back. */
const LINEAR = Float32Array.from({ length: 256 }, (_, i) => { const c = i / 255; return c <= 0.04045 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4; });
const ENCODE = Uint8ClampedArray.from({ length: 4096 }, (_, i) => { const c = i / 4095; return 255 * (c <= 0.0031308 ? c * 12.92 : 1.055 * c ** (1 / 2.4) - 0.055) + 0.5; });
const luminance = (r: number, g: number, b: number) => 0.2126 * LINEAR[r | 0] + 0.7152 * LINEAR[g | 0] + 0.0722 * LINEAR[b | 0];
/** Above this a colour reads as light: it has more contrast with black than with white. */
const LIGHT = 0.18;
let parser: CanvasRenderingContext2D | null = null;
/** Any CSS colour as [r, g, b, alpha], or null if the browser can't read it. */
function cssRgba(css: string): [number, number, number, number] | null {
  parser ??= document.createElement("canvas").getContext("2d");
  if (!parser) return null;
  parser.fillStyle = "#000"; parser.fillStyle = css;
  const v = String(parser.fillStyle), m = v[0] === "#" ? hexToRgb(v) : /rgba?\(([^)]+)\)/.exec(v)?.[1].split(/[\s,/]+/).filter(Boolean).map(Number);
  return m && m.length >= 3 ? [m[0], m[1], m[2], m[3] ?? 1] : null;
}
/**
 * The same contrast on the other kind of background: a glyph with luminance Y on black gets the luminance whose
 * contrast with white is the same (and back again: it is its own inverse). Hue is kept; light is scaled or mixed with white.
 * boost multiplies that contrast: on paper it makes up for the glow that is switched off there.
 */
function flipColour(out: Vec3, r: number, g: number, b: number, boost = 1) {
  const Y = luminance(r, g, b), T = clamp(0.0525 / ((Y + 0.05) * boost) - 0.05), down = T <= Y, k = down ? (Y > 0 ? T / Y : 0) : (T - Y) / (1 - Y || 1);
  out[0] = r; out[1] = g; out[2] = b;
  for (let j = 0; j < 3; j++) { const l = LINEAR[out[j] | 0]; out[j] = ENCODE[((down ? l * k : l + (1 - l) * k) * 4095) | 0]; }
}
/** 256 colours across the stops: index = lum (or depth) × 255. */
function buildLut(stops: string[]) {
  const lut = new Uint8Array(768), rgb = stops.map(hexToRgb);
  for (let i = 0; i < 256; i++) {
    const p = (i / 255) * (rgb.length - 1), a = rgb[Math.floor(p)], b = rgb[Math.min(rgb.length - 1, Math.floor(p) + 1)];
    for (let c = 0; c < 3; c++) lut[i * 3 + c] = mix(a[c], b[c], p - Math.floor(p));
  }
  return lut;
}
const toSpecs = (style: AsciiStageProps["style"]) =>
  (Array.isArray(style) ? style : [style ?? "classic"]).map((s) =>
    typeof s === "object" ? s : s in STYLES ? { style: s as StyleName } : { style: "classic" as StyleName, chars: s || " " });

export type Geometry = { cols: number; rows: number; px: number; py: number; ox: number; oy: number; sx: number; sy: number };

/**
 * The drawing core, without a loop: size it, then call draw(t) for each frame.
 * The stage uses one; anything else that wants still frames (a row of thumbnails) can make its own.
 */
export function createRenderer(canvas: HTMLCanvasElement, host: Element, getProps: () => AsciiStageProps, onFont?: () => void) {
  const main = canvas.getContext("2d")!;
  let dpr = 1, W = 0, H = 0, cssW = 0, cols = 0, rows = 0, px = 1, py = 1, sw = 1, sh = 1, ox = 0, oy = 0, sx = 1, sy = 1, level = 0, frame = 0;
  let xs = new Int32Array(0), ys = new Int32Array(0), layoutKey = "", atlasKey = "", lutKey = "\u0000", seedKey = NaN, fontsAsked = "";
  let atlas: Surface | null = null, ax = new Int32Array(0), ay = new Int32Array(0), bevel: Surface | null = null;
  let layers: { kind: number; map: Int16Array; base: number; top: number }[] = [], edgeSlots = new Int16Array(4).fill(-1);
  let lut = new Uint8Array(768), flat: Vec3 | null = null, byDepth = false, source = true, inkLight = true;
  // What is behind the glyphs, looked up every 30 frames and whenever the props change: light flips the ink.
  let backdrop = { light: false, css: "rgb(0,0,0)" }, probedAt = -99, probedFor: AsciiStageProps | null = null, blendSet = "";
  const flipped: Vec3 = [0, 0, 0];
  // The stage's cells. The same arrays as the field's, except under braille, which samples the field finer.
  let cell: Pick<FieldContext, "lum" | "r" | "g" | "b" | "alpha" | "layer" | "depth"> = { lum: new Float32Array(0), r: new Uint8ClampedArray(0), g: new Uint8ClampedArray(0), b: new Uint8ClampedArray(0), alpha: new Float32Array(0), layer: new Uint8Array(0), depth: new Float32Array(0) };
  let bits = new Uint8Array(0), bricks = new Int32Array(0), drawn = new Int16Array(0), glyphs: string[] = [];
  const colour = surface(1, 1), glowMap = surface(1, 1), glow = surface(1, 1);
  let colourImg = new ImageData(1, 1), glowImg = new ImageData(1, 1);
  // Full-size layers are made only when their effect is on: at 2880 × 2945 each one is 34 MB.
  let scratch: [Surface, Ctx2D] | null = null, vignette: Surface | null = null, glowSoft: [Surface, Ctx2D] | null = null;
  let scanPattern: CanvasPattern | null = null, grainPattern: CanvasPattern | null = null;
  const pointer: Pointer = { x: -1, y: -1, down: false, inside: false };
  const ctx = { pointer, ...helpers } as FieldContext; // the rest is filled in by layout() and draw()
  let raw: AsciiStageProps | null = null, merged = getProps();

  /** The props, with the first style's defaults (Phosphor's green and scanlines) under anything left unset. */
  function props() {
    const p = getProps();
    if (p !== raw) {
      raw = p;
      const defaults = STYLES[toSpecs(p.style)[0].style].defaults ?? {};
      merged = { ...defaults, ...Object.fromEntries(Object.entries(p).filter(([, v]) => v !== undefined)) } as AsciiStageProps;
    }
    return merged;
  }

  /** Fit the grid to the canvas. Pixel styles get whole-pixel cells, centred, so every square and dot stays sharp. */
  function layout() {
    const p = props(), ls = p.letterSpacing ?? 0, specs = toSpecs(p.style), defs = specs.map((s) => STYLES[s.style]);
    const kinds = defs.map((d) => K[d.kind]), aspect = p.cellAspect ?? defs[0].aspect ?? 0.55;
    const snap = kinds.some((k) => k > K.sparse);
    [sx, sy] = kinds.includes(K.braille) ? [2, 4] : [1, 1];
    const base = p.cols === undefined || p.cols === "auto" ? clamp(Math.floor(cssW / ((p.fontSize ?? 14) * 0.6 + ls)), p.minCols ?? 1, p.maxCols ?? 1e4) : p.cols;
    cols = Math.max(4, Math.round(base * 0.85 ** Math.max(0, level - 1)));
    if (snap) {
      px = Math.max(1, Math.floor(W / cols)); py = Math.max(1, Math.round(px / aspect)); rows = Math.max(1, Math.floor(H / py));
      ox = (W - cols * px) >> 1; oy = (H - rows * py) >> 1;
    } else {
      px = W / cols; rows = Math.max(1, Math.round(H / (px / aspect))); py = H / rows; ox = oy = 0;
    }
    sw = Math.ceil(px); sh = Math.ceil(py);
    xs = Int32Array.from({ length: cols }, (_, x) => ox + Math.round(x * px));
    ys = Int32Array.from({ length: rows }, (_, y) => oy + Math.round(y * py));
    const n = cols * rows, fn = n * sx * sy;
    if (drawn.length !== n) drawn = new Int16Array(n).fill(-1);
    const arrays = (m: number) => ({ lum: new Float32Array(m), r: new Uint8ClampedArray(m), g: new Uint8ClampedArray(m), b: new Uint8ClampedArray(m), alpha: new Float32Array(m), layer: new Uint8Array(m), depth: new Float32Array(m) });
    if (ctx.lum?.length !== fn) Object.assign(ctx, arrays(fn));
    cell = sx === 1 ? ctx : cell.lum.length === n ? cell : arrays(n);
    bits = new Uint8Array(sx === 1 ? 0 : n); bricks = new Int32Array(kinds.includes(K.bricks) ? n : 0);
    Object.assign(ctx, { cols: cols * sx, rows: rows * sy, aspect: (px / sx) / (py / sy) });
    [colour[0].width, colour[0].height] = [glowMap[0].width, glowMap[0].height] = [cols, rows];
    colourImg = new ImageData(cols, rows); glowImg = new ImageData(cols, rows);
    [glow[0].width, glow[0].height] = [Math.ceil(W / 4), Math.ceil(H / 4)];
    scratch = vignette = null; scanPattern = grainPattern = null;

    // The atlas: every glyph and shape the active styles use, once each, white on transparent.
    const family = p.font || getComputedStyle(host).getPropertyValue("--ascii-font").trim() || "ui-monospace, Menlo, Consolas, monospace";
    if (family !== fontsAsked) { fontsAsked = family; document.fonts.load(`16px ${family}`).catch(() => undefined).then(() => { layoutKey = atlasKey = ""; onFont?.(); }); }
    const fontPx = Math.max(4, (px - ls * dpr) / 0.6), unit = Math.max(1, Math.round(dpr));
    const glyphLayers = kinds.some((k) => k <= K.sparse);
    const chars = [...new Set(specs.map((s, i) => (kinds[i] <= K.sparse ? s.chars ?? defs[i].chars ?? "" : "")).join("") + (p.outlines && glyphLayers ? "|/-\\" : ""))].filter((c) => c !== " ");
    const key = `${sw}x${sh}|${fontPx}|${family}|${chars.join("")}|${kinds.join()}|${specs.map((s) => s.shape).join()}|${unit}`;
    const slot = new Map<string, number>(), draws: ((x: Ctx2D) => void)[] = [];
    const add = (k: string, d: (x: Ctx2D) => void) => { if (!slot.has(k)) { slot.set(k, draws.length); draws.push(d); } return slot.get(k)!; };
    // The character each slot stands for, for text(): glyphs are themselves; shapes get the nearest character.
    const glyphOf = (k: string) => k.length === 1 ? k : k[0] === "b" ? String.fromCharCode(0x2800 + Number(k.slice(1))) : k[0] === "d" ? ".·•●"[Math.min(3, (Number(k.slice(1)) - 1) >> 2)] : k === "square" ? "■" : "█";
    const font = `${fontPx}px ${family}`, cx = sw / 2, cy = sh / 2;
    chars.forEach((c) => add(c, (x) => { x.font = font; x.textAlign = "center"; x.textBaseline = "middle"; x.fillText(c, cx, cy + fontPx * 0.04); }));
    const circle = (x: Ctx2D, ccx: number, ccy: number, r: number) => { x.beginPath(); x.arc(ccx, ccy, r, 0, Math.PI * 2); x.fill(); };
    // Braille dots: whole-pixel squares while small (every pixel fully on or off), circles once they are big enough to read as round.
    const gap = unit, d = Math.max(1, Math.round(Math.min(sw / 2, sh / 4) * 0.62));
    layers = specs.map((s, i) => {
      const kind = kinds[i];
      if (kind <= K.sparse) {
        const ramp = s.chars ?? defs[i].chars ?? CLASSIC;
        return { kind, map: Int16Array.from([...ramp], (c) => (c === " " ? -1 : add(c, () => undefined))), base: 0, top: [...ramp].length - 1 };
      }
      let base = 0;
      if (kind === K.braille) for (let b = 1; b < 256; b++) {
        const at = add(`b${b}`, (x) => { for (let k = 0; k < 8; k++) if (b & (1 << k)) { const [c, r] = BRAILLE_DOTS[k]; const qx = Math.round(((c + 0.5) * sw) / 2 - d / 2), qy = Math.round(((r + 0.5) * sh) / 4 - d / 2); if (d < 7) x.fillRect(qx, qy, d, d); else circle(x, qx + d / 2, qy + d / 2, d / 2); } });
        if (b === 1) base = at - 1;
      }
      if (kind === K.dots) for (let k = 1; k <= 16; k++) { const at = add(`d${k}`, (x) => circle(x, cx, cy, Math.sqrt(k / 16) * 0.5 * Math.min(sw, sh))); if (k === 1) base = at - 1; }
      if (kind === K.dither) base = s.shape === "block" ? add("block", (x) => x.fillRect(0, 0, sw, sh)) : add("square", (x) => { const q = Math.max(1, Math.round(Math.min(sw, sh) * 0.7)); x.fillRect((sw - q) >> 1, (sh - q) >> 1, q, q); });
      if (kind === K.tiles || kind === K.bricks) base = add("tile", (x) => x.fillRect(0, 0, Math.max(1, sw - gap), Math.max(1, sh - gap)));
      return { kind, map: new Int16Array(0), base, top: 0 };
    });
    edgeSlots = Int16Array.from(["-", "\\", "|", "/"], (c) => slot.get(c) ?? -1);
    glyphs = []; for (const [k, i] of slot) glyphs[i] = glyphOf(k);
    if (key !== atlasKey) {
      atlasKey = key;
      const perRow = Math.max(1, Math.floor(4096 / sw)), count = Math.max(1, draws.length);
      const [a, x] = surface(Math.min(count, perRow) * sw, Math.ceil(count / perRow) * sh);
      ax = Int32Array.from(draws, (_, i) => (i % perRow) * sw); ay = Int32Array.from(draws, (_, i) => Math.floor(i / perRow) * sh);
      x.fillStyle = "#fff";
      // Each shape clipped to its own slot, so overhangs never bleed into a neighbour.
      draws.forEach((dr, i) => { x.save(); x.beginPath(); x.rect(ax[i], ay[i], sw, sh); x.clip(); x.translate(ax[i], ay[i]); dr(x); x.restore(); });
      atlas = a;
      if (kinds.includes(K.bricks)) bevel = brickBevel(unit);
    }
    // Detailed: sort its characters by the ink each one actually puts down in this font.
    specs.forEach((s, i) => { if (s.style === "detailed" && !s.chars) sortByInk(layers[i]); });
  }

  function sortByInk(L: (typeof layers)[number]) {
    const [, x] = surface(sw, sh, true), ink = new Map<number, number>();
    for (const s of L.map) if (s >= 0 && atlas) {
      x.clearRect(0, 0, sw, sh); x.drawImage(atlas, ax[s], ay[s], sw, sh, 0, 0, sw, sh);
      const data = x.getImageData(0, 0, sw, sh).data; let sum = 0;
      for (let k = 3; k < data.length; k += 4) sum += data[k];
      ink.set(s, sum);
    }
    L.map = Int16Array.from([-1, ...[...L.map].filter((s) => s >= 0).sort((a, b) => ink.get(a)! - ink.get(b)!)]);
  }

  function brickBevel(unit: number) {
    const [b, x] = surface(sw, sh), w = Math.max(1, sw - unit), h = Math.max(1, sh - unit), r = Math.min(w, h) * 0.3;
    x.fillStyle = "rgba(255,255,255,0.42)"; x.fillRect(0, 0, w, unit); x.fillRect(0, 0, unit, h);
    x.fillStyle = "rgba(0,0,0,0.38)"; x.fillRect(0, h - unit, w, unit); x.fillRect(w - unit, 0, unit, h);
    x.lineWidth = unit;
    for (const [col, from] of [["rgba(255,255,255,0.5)", Math.PI * 0.75], ["rgba(0,0,0,0.45)", Math.PI * 1.75]] as const) {
      x.strokeStyle = col; x.beginPath(); x.arc(w / 2, h / 2, r, from, from + Math.PI); x.stroke();
    }
    return b;
  }

  function palette(p: AsciiStageProps) {
    const spec = p.palette ?? "source", key = `${JSON.stringify(spec)}|${p.colour}`;
    if (key === lutKey) return;
    lutKey = key;
    const stops = typeof spec === "string" ? PALETTES[spec] ?? [] : Array.isArray(spec) ? spec : spec.stops;
    flat = p.colour ? hexToRgb(p.colour) : null;
    byDepth = typeof spec === "object" && !Array.isArray(spec) && spec.by === "depth";
    source = !flat && !stops.length;
    if (stops.length) lut = buildLut(stops);
    // Light ink: what the brightest cells get reads as light. The field's own colours count as light.
    let top = 0;
    if (flat) top = luminance(...flat);
    else if (source) top = 1;
    else for (let i = 0; i < 768; i += 3) top = Math.max(top, luminance(lut[i], lut[i + 1], lut[i + 2]));
    inkLight = top > LIGHT;
  }

  /** The stage's own background if it paints one, else the nearest painted box behind it (the page; white if none). */
  function probe(p: AsciiStageProps) {
    if (raw === probedFor && frame - probedAt < 30) return;
    probedFor = raw; probedAt = frame;
    let c = p.background && p.background !== "transparent" ? cssRgba(p.background) : null;
    if (!c || c[3] < 0.5) {
      c = null;
      for (let el: Element | null = host; el && !c; el = el.parentElement ?? ((el.getRootNode() as ShadowRoot).host ?? null)) {
        const v = cssRgba(getComputedStyle(el).backgroundColor);
        if (v && v[3] >= 0.5) c = v;
      }
    }
    const [r, g, b] = c ?? [255, 255, 255], css = `rgb(${r | 0},${g | 0},${b | 0})`;
    if (css !== backdrop.css) backdrop = { light: luminance(r, g, b) > LIGHT, css };
  }

  /** Braille samples the field at 2 × 4 per cell: average it down, and light each cell's dots by ordered threshold. */
  function resolve() {
    const f = ctx, fc = cols * sx;
    for (let y = 0, i = 0; y < rows; y++) for (let x = 0; x < cols; x++, i++) {
      let l = 0, a = 0, r = 0, g = 0, b = 0, dep = 2, dots = 0;
      for (let k = 0; k < 8; k++) {
        const [c, rr] = BRAILLE_DOTS[k], j = (y * 4 + rr) * fc + x * 2 + c, v = clamp(f.lum[j]) * f.alpha[j];
        l += f.lum[j]; a += f.alpha[j]; r += f.r[j]; g += f.g[j]; b += f.b[j];
        if (f.depth[j] >= 0 && f.depth[j] < dep) dep = f.depth[j];
        if (v > (BRAILLE_ORDER[rr * 2 + c] + 0.5) / 8) dots |= 1 << k;
      }
      cell.lum[i] = l / 8; cell.alpha[i] = a / 8; cell.r[i] = r / 8; cell.g[i] = g / 8; cell.b[i] = b / 8;
      cell.depth[i] = dep > 1 ? -1 : dep; cell.layer[i] = f.layer[(y * 4) * fc + x * 2]; bits[i] = dots;
    }
  }

  function finishing(p: AsciiStageProps) {
    const unit = Math.max(1, Math.round(dpr));
    if (p.chroma) {
      const [s, x] = (scratch ??= surface(W, H));
      for (const [tint, dx] of [["#f00", -unit], ["#00f", unit]] as const) {
        x.globalCompositeOperation = "source-over"; x.fillStyle = tint; x.fillRect(0, 0, W, H);
        x.globalCompositeOperation = "multiply"; x.drawImage(canvas, 0, 0);
        x.globalCompositeOperation = "destination-in"; x.drawImage(canvas, 0, 0);
        main.globalCompositeOperation = "lighter"; main.globalAlpha = clamp(p.chroma); main.drawImage(s, dx, 0);
      }
    }
    // Glow, scanlines and grain add light: on a light page they only grey it, so they are off there.
    const dark = !backdrop.light;
    if (p.glow && level < 1 && dark) {
      // Blur the per-cell light (colour × lum), not the drawn frame: reading the
      // frame back would stall the GPU, and this source is only cols × rows pixels.
      const [gc, gx] = glow;
      glowMap[1].putImageData(glowImg, 0, 0);
      gx.clearRect(0, 0, gc.width, gc.height);
      if (canFilter(gx)) {
        gx.filter = `blur(${Math.max(1, px / 5)}px)`;
        gx.drawImage(glowMap[0], (ox / W) * gc.width, (oy / H) * gc.height, ((cols * px) / W) * gc.width, ((rows * py) / H) * gc.height);
        gx.filter = "none";
      } else {
        // No canvas filter (Safari before 18): two smoothed scalings, down to a third and back up, stand in for the blur.
        const [sc, sx] = (glowSoft ??= surface(1, 1)), w = Math.max(1, Math.ceil(gc.width / 3)), h = Math.max(1, Math.ceil(gc.height / 3));
        if (sc.width !== w || sc.height !== h) [sc.width, sc.height] = [w, h];
        sx.clearRect(0, 0, w, h);
        sx.drawImage(glowMap[0], (ox / W) * w, (oy / H) * h, ((cols * px) / W) * w, ((rows * py) / H) * h);
        gx.drawImage(sc, 0, 0, gc.width, gc.height);
      }
      main.globalCompositeOperation = "lighter";
      for (let k = p.glow; k > 0; k -= 1) { main.globalAlpha = Math.min(1, k); main.drawImage(gc, 0, 0, W, H); }
    }
    main.globalAlpha = 1;
    if (p.scanlines && dark) {
      if (!scanPattern) { const [s, x] = surface(1, 2 * unit); x.fillStyle = "#000"; x.fillRect(0, unit, 1, unit); scanPattern = main.createPattern(s, "repeat"); }
      main.globalCompositeOperation = "source-atop"; main.globalAlpha = clamp(p.scanlines); main.fillStyle = scanPattern!; main.fillRect(0, 0, W, H);
    }
    if (p.grain && dark) {
      if (!grainPattern) {
        const [s, x] = surface(128, 128), img = x.createImageData(128, 128), rnd = mulberry32(7);
        for (let i = 0; i < img.data.length; i += 4) { img.data.fill(rnd() ** 3 * 255, i, i + 3); img.data[i + 3] = 255; }
        x.putImageData(img, 0, 0); grainPattern = main.createPattern(s, "repeat");
      }
      main.globalCompositeOperation = "lighter"; main.globalAlpha = clamp(p.grain) * 0.5;
      const gx = (hash(frame, 1) * 128) | 0, gy = (hash(frame, 2) * 128) | 0;
      main.translate(-gx, -gy); main.fillStyle = grainPattern!; main.fillRect(gx, gy, W, H); main.setTransform(1, 0, 0, 1, 0, 0);
    }
    main.globalAlpha = 1;
    if (p.curve) {
      // Barrel: rows narrow towards the top and bottom, then columns towards the sides. Whole-pixel strips, so no seams.
      const [s, x] = (scratch ??= surface(W, H)), k = clamp(p.curve) * 0.14, N = 48;
      for (const pass of [0, 1]) {
        x.globalCompositeOperation = "copy"; x.drawImage(canvas, 0, 0);
        main.globalCompositeOperation = "source-over"; main.clearRect(0, 0, W, H);
        const len = pass ? W : H;
        for (let i = 0; i < N; i++) {
          const a = Math.floor((i * len) / N), b = Math.floor(((i + 1) * len) / N), v = (a + b) / len - 1, sc = 1 / (1 + k * v * v);
          if (pass) main.drawImage(s, a, 0, b - a, H, a, (H - H * sc) / 2, b - a, H * sc);
          else main.drawImage(s, 0, a, W, b - a, (W - W * sc) / 2, a, W * sc, b - a);
        }
      }
    }
    if (p.vignette) {
      if (!vignette) {
        const [v, x] = surface(W, H), g = x.createRadialGradient(W / 2, H / 2, Math.min(W, H) * 0.3, W / 2, H / 2, Math.hypot(W, H) / 2);
        g.addColorStop(0, "rgba(0,0,0,0)"); g.addColorStop(1, "#000"); x.fillStyle = g; x.fillRect(0, 0, W, H); vignette = v;
      }
      main.globalCompositeOperation = "destination-out"; main.globalAlpha = clamp(p.vignette); main.drawImage(vignette, 0, 0);
    }
    main.globalCompositeOperation = "source-over"; main.globalAlpha = 1;
  }

  /** Run the field at time t and draw it. Returns the milliseconds it took. */
  function draw(t: number, dt = 0, scrollProgress = 0) {
    const p = props(), start = performance.now();
    if (W < 1 || H < 1) return 0; // not laid out yet: nothing to size the grid by
    const key = `${JSON.stringify(p.style)}|${p.cols}|${p.minCols}|${p.maxCols}|${p.fontSize}|${p.font}|${p.cellAspect}|${p.letterSpacing}|${p.outlines ? 1 : 0}|${level}|${W}x${H}`;
    if (key !== layoutKey) { layoutKey = key; layout(); }
    if (!atlas || !rows) return 0;
    palette(p);
    probe(p);
    const bl = p.blend === "multiply" ? "multiply" : "";
    if (bl !== blendSet) { blendSet = bl; canvas.style.mixBlendMode = bl; }
    const seed = p.seed ?? 1;
    if (seed !== seedKey) { seedKey = seed; Object.assign(ctx, makeNoise(seed)); }
    Object.assign(ctx, { t, dt, frame, seed, rand: mulberry32((seed * 7919) ^ (frame * 104729)), scrollProgress, pending: false, paper: backdrop.light, trueColour: false });
    const f = ctx;
    f.lum.fill(0); f.alpha.fill(1); f.r.fill(255); f.g.fill(255); f.b.fill(255); f.layer.fill(0); f.depth.fill(-1);
    p.field(ctx);
    frame++;
    if (sx !== 1) resolve();
    // Light glyphs on a light page (or dark on dark) swap to the same contrast on the other side. A photo's own colours stay: it inverted lum instead.
    const flip = backdrop.light === inkLight && !(ctx.trueColour && source);
    // Glow is off on paper: the ink gets the contrast it would have added back (up to half again, at full glow).
    const boost = flip && backdrop.light ? 1 + clamp(p.glow ?? 0) * 0.5 : 1;

    main.globalCompositeOperation = "source-over";
    main.clearRect(0, 0, W, H);
    const { lum, r, g, b, alpha, layer, depth } = cell, c = colourImg.data, gl = glowImg.data;
    const thr = mix(0.6, 0.1, clamp(p.outlines ?? 0)), outline = !!p.outlines && edgeSlots[0] >= 0, epoch = Math.floor(t * 0.5) + seed;
    let nb = 0;
    for (let y = 0, i = 0; y < rows; y++) {
      for (let x = 0; x < cols; x++, i++) {
        const o = i * 4, L = layers[layer[i]] ?? layers[0];
        let a = alpha[i], l = clamp(lum[i]), s = -1;
        if (a > 0.004) switch (L.kind) {
          case K.ramp:
          case K.sparse:
            if (outline && x > 0 && y > 0 && x < cols - 1 && y < rows - 1 && l > 0.05) {
              // Sobel on lum; the edge runs across the gradient: (-gy, gx), y pointing down.
              const u = i - cols, d = i + cols;
              const gx = lum[u + 1] + 2 * lum[i + 1] + lum[d + 1] - lum[u - 1] - 2 * lum[i - 1] - lum[d - 1];
              const gy = lum[d - 1] + 2 * lum[d] + lum[d + 1] - lum[u - 1] - 2 * lum[u] - lum[u + 1];
              if (gx * gx + gy * gy > thr * thr * 16) { const deg = ((Math.atan2(gx, -gy) * 180) / Math.PI + 180) % 180; s = edgeSlots[Math.floor(((deg + 22.5) % 180) / 45)]; }
            }
            if (s >= 0) break;
            if (L.kind === K.ramp) s = L.map[(l * L.top + 0.5) | 0];
            else if (l >= SPARSE_CUT) s = L.map[1 + (((l - SPARSE_CUT) / (1 - SPARSE_CUT)) * (L.top - 1) + 0.5) | 0];
            else if (hash(x, y, epoch) < 0.02) { s = L.map[1 + ((hash(y, x, epoch) * 3) | 0)]; a *= 0.28; l = SPARSE_CUT; } // dust
            break;
          case K.braille: s = bits[i] ? L.base + bits[i] : -1; break;
          case K.dots: { const k = Math.round(l * 16); s = k ? L.base + k : -1; break; }
          case K.dither: s = l > BAYER[(y & 7) * 8 + (x & 7)] ? L.base : -1; break;
          case K.tiles: s = l > 0.03 ? L.base : -1; break;
          case K.bricks: s = l > 0.03 ? L.base : -1; if (s >= 0) bricks[nb++] = i; break;
        }
        drawn[i] = s;
        if (s < 0) { c[o + 3] = gl[o + 3] = 0; continue; }
        main.drawImage(atlas, ax[s], ay[s], sw, sh, xs[x], ys[y], sw, sh);
        let cr: number, cg: number, cb: number;
        if (flat) [cr, cg, cb] = flat;
        else if (source) { cr = r[i]; cg = g[i]; cb = b[i]; }
        else if (byDepth && depth[i] >= 0) {
          // Hue from depth; brightness still from lum, so far, dim cells don't shine as brightly as near ones.
          const k = ((depth[i] * 255) | 0) * 3, v = 0.35 + 0.65 * l;
          cr = lut[k] * v; cg = lut[k + 1] * v; cb = lut[k + 2] * v;
        } else { const k = ((l * 255) | 0) * 3; cr = lut[k]; cg = lut[k + 1]; cb = lut[k + 2]; }
        if (L.kind === K.bricks) {
          let best = 0, bd = Infinity;
          for (let q = 0; q < 16; q++) { const [qr, qg, qb] = brickRgb[q], dd = (qr - cr) ** 2 + (qg - cg) ** 2 + (qb - cb) ** 2; if (dd < bd) { bd = dd; best = q; } }
          [cr, cg, cb] = brickRgb[best];
        }
        if (flip) { flipColour(flipped, cr, cg, cb, boost); [cr, cg, cb] = flipped; }
        c[o] = gl[o] = cr; c[o + 1] = gl[o + 1] = cg; c[o + 2] = gl[o + 2] = cb;
        c[o + 3] = a * 255; gl[o + 3] = a * l * 255;
      }
    }
    // Tint every shape at once: the colour map, one pixel per cell, stretched over the grid.
    colour[1].putImageData(colourImg, 0, 0);
    main.globalCompositeOperation = "source-in";
    main.imageSmoothingEnabled = false;
    main.drawImage(colour[0], 0, 0, cols, rows, ox, oy, cols * px, rows * py);
    main.imageSmoothingEnabled = true;
    if (nb && bevel) {
      main.globalCompositeOperation = "source-atop";
      for (let k = 0; k < nb; k++) main.drawImage(bevel, xs[bricks[k] % cols], ys[(bricks[k] / cols) | 0]);
    }
    finishing(p);
    return performance.now() - start;
  }

  return {
    ctx, pointer, draw,
    /** Device-pixel size of the canvas, its CSS width and the pixel ratio. */
    resize(w: number, h: number, ratio: number, cssWidth: number) {
      [W, H, dpr, cssW] = [w, h, ratio, cssWidth];
      [canvas.width, canvas.height] = [Math.max(1, W), Math.max(1, H)];
      layoutKey = "";
    },
    /** A font finished loading: rebuild the glyph atlas with it on the next frame. */
    refont() { layoutKey = atlasKey = ""; },
    /** 0 full quality, 1 glow off, 2 and 3 also 15% fewer columns each. */
    set level(v: number) { level = v; },
    get level() { return level; },
    geometry: (): Geometry => ({ cols, rows, px, py, ox, oy, sx, sy }),
    /** The last frame as text, one line per row: the characters glyph styles drew, and the nearest ones for shapes. */
    text: () => Array.from({ length: rows }, (_, y) => Array.from(drawn.subarray(y * cols, (y + 1) * cols), (s) => (s < 0 ? " " : glyphs[s] ?? " ")).join("").trimEnd()).join("\n"),
    /** What is behind the glyphs, as last looked up: light or not, and its colour. */
    get backdrop() { return backdrop; },
    dispose() { atlas = scratch = vignette = bevel = null; },
  };
}
const brickRgb = BRICK.map(hexToRgb);

/* ── The stage: loop, sizing, pointer, labels and the Pause button ──────── */

const QUALITY_MS = 14;
const MOTION = "(prefers-reduced-motion: reduce)";
const UI_FONT = "var(--font-ui, 'Instrument Sans', ui-sans-serif, system-ui, sans-serif)";
const BUTTON_CSS = `position:absolute;right:8px;bottom:8px;padding:4px 10px;font-family:${UI_FONT};font-size:12px;line-height:1.4;color:#E8E5DE;background:rgba(0,0,0,0.72);border:1px solid #26262A;border-radius:0;cursor:pointer`;
const LABEL_CSS = `position:absolute;left:0;top:0;white-space:nowrap;font-family:${UI_FONT};font-size:11px;line-height:1.35;pointer-events:auto;user-select:text;font-variant-numeric:tabular-nums`;
const clock = (t: number) => `${Math.floor(t / 60)}:${(t % 60).toFixed(2).padStart(5, "0")}`;
const el = <K extends keyof HTMLElementTagNameMap>(tag: K, css = "", attrs: Record<string, string> = {}) => {
  const e = document.createElement(tag);
  if (css) e.style.cssText = css;
  for (const [k, v] of Object.entries(attrs)) e.setAttribute(k, v);
  return e;
};

/** Everything a stage takes except the field. */
export type StageOptions = Omit<AsciiStageProps, "field">;

export type Stage = {
  /** New options, replacing the old ones (pass every option you want kept). A field passed here replaces the field too. */
  update(options: StageOptions & { field?: AsciiStageProps["field"] }): void;
  /** Pause or play, as the stage's own button does. The paused option still wins. */
  pause(): void;
  play(): void;
  /** While stopped, draw the frame at t seconds. */
  seek(t: number): void;
  /** Stop, and remove what the stage added to the page. */
  destroy(): void;
  /** The frame on screen as text (for "Copy as text"). */
  text(): string;
  readonly running: boolean;
};

const stages = new WeakMap<HTMLCanvasElement, Stage>();
/** The stage drawing on a canvas, if any: for page code that finds the canvas in the DOM (a "Copy as text" button). */
export const stageOf = (canvas: HTMLCanvasElement) => stages.get(canvas);

/**
 * A stage on a <canvas>, with no framework: the loop, sizing, pointer, the callouts and clock over the canvas, the
 * Pause / Play button, reduced motion (a poster frame and Play), off-screen and hidden-tab pauses and adaptive
 * quality. Its labels and button go in the canvas's parent, which should be position: relative and sized.
 */
export function createStage(canvas: HTMLCanvasElement, field: AsciiStageProps["field"], options: StageOptions = {}): Stage {
  const host = canvas.parentElement;
  if (!host) throw new Error("createStage: the canvas needs a parent element");
  const motion = matchMedia(MOTION);
  let latest: AsciiStageProps = { ...options, field };
  let alive = true, raf = 0, last = 0, t = 0, inView = true, wantRun = false, fontReady = false, drawn = 0, labelsAt = -1e9, retry = 0, sought = false;
  let dpr = 1, W = 0, H = 0, userPaused = false, played = false;
  let overlay: HTMLDivElement | null = null, overlayKey = "", button: HTMLButtonElement | null = null;
  const times: number[] = [];
  let statsAt = 0, statsFrames = 0;
  const R = createRenderer(canvas, host, () => latest, () => { if (alive && !raf && fontReady) frame(0); });
  const isRunning = () => !latest.paused && !userPaused && (!motion.matches || played);

  /** Draw one frame, refresh the labels at 10 Hz, keep the stats. */
  function frame(dt: number) {
    const rect = host!.getBoundingClientRect(), vh = innerHeight || 1;
    const seen = R.backdrop, ms = R.draw(t, dt, clamp((vh - rect.top) / (vh + rect.height)));
    if (R.backdrop !== seen) chrome(); // the page behind turned light or dark: the labels' ink follows
    drawn++;
    if (!raf || performance.now() - labelsAt >= 100) { labelsAt = performance.now(); labels(); }
    if (!raf && R.ctx.pending && !retry) retry = window.setTimeout(() => { retry = 0; if (alive && !raf) frame(0); }, 150);
    report(ms);
    latest.onTime?.(t);
  }

  /** Callout leaders (30° then flat) and the clock, as text over the canvas so they stay sharp and selectable. */
  function labels() {
    const box = overlay, p = latest;
    if (!box) return;
    const { cols, rows, px, py, ox, oy, sx, sy } = R.geometry(), lines = box.querySelectorAll("polyline");
    box.querySelectorAll<HTMLElement>("[data-callout]").forEach((node, i) => {
      const c = p.callouts?.[i], at = c?.anchor(R.ctx), line = lines[i];
      const ax = at ? (ox + (at.x / (cols * sx)) * cols * px) / dpr : -1, ay = at ? (oy + (at.y / (rows * sy)) * rows * py) / dpr : -1;
      const show = !!c && ax >= 0 && ay >= 0 && ax <= W / dpr && ay <= H / dpr;
      node.style.visibility = line.style.visibility = show ? "visible" : "hidden";
      if (!show) return;
      const [first, second = ""] = c.label(R.ctx).split("\n");
      const [a, b] = node.children as unknown as HTMLElement[];
      if (a.textContent !== first) a.textContent = first;
      if (b.textContent !== second) b.textContent = second;
      // A label stays on the side its piece chose (the other side may cover the subject); one with no side may flip.
      // Where it doesn't fit, as on a small phone stage, it is left out.
      const want = c.side ? (c.side === "left" ? -1 : 1) : ax > (W / dpr) * 0.62 ? -1 : 1, room = (d: number) => (d < 0 ? ax - 56.5 : W / dpr - ax - 56.5) - node.offsetWidth >= 4;
      const dir = room(want) ? want : !c.side && room(-want) ? -want : 0;
      if (!dir) { node.style.visibility = line.style.visibility = "hidden"; return; }
      const up = ay > 64 ? -1 : 1, bx = ax + dir * 22.5, by = ay + up * 13, cx = bx + dir * 28;
      line.setAttribute("points", `${ax},${ay} ${bx},${by} ${cx},${by}`);
      node.style.transform = `translate(${cx + dir * 6}px, ${by}px) translate(${dir < 0 ? "-100%" : "0"}, -50%)`;
      node.style.textAlign = dir < 0 ? "right" : "left";
    });
    const time = box.querySelector<HTMLElement>("[data-clock]");
    if (time) { time.textContent = clock(t); time.style.fontSize = W / dpr < 520 ? "14px" : "20px"; }
  }

  /** Stats, and adaptive quality: a slow median drops glow, then 15% of the columns, twice at most. */
  function report(ms: number) {
    times.push(ms);
    statsFrames++;
    if (times.length >= 30) {
      const median = [...times].sort((a, b) => a - b)[15];
      times.length = 0;
      if (median > QUALITY_MS && R.level < 3 && wantRun) R.level++;
    }
    const now = performance.now(), { cols, rows } = R.geometry();
    if (now - statsAt >= 500) {
      latest.onStats?.({ fps: statsAt ? Math.round((statsFrames * 1000) / (now - statsAt)) : 0, ms: Math.round(ms * 100) / 100, cols, rows, level: R.level });
      statsAt = now; statsFrames = 0;
    }
  }

  function tick(now: number) {
    raf = requestAnimationFrame(tick);
    const p = latest, interval = 1000 / clamp(p.fps ?? 30, 1, 60);
    if (last && now - last < interval - 1.5) return;
    const dt = ((last ? Math.min(now - last, 100) : 0) / 1000) * (p.speed ?? 1); // capped, so a hidden tab never jumps
    last = now; t += dt;
    frame(dt);
  }

  /** Start or stop the loop; a stopped stage still shows a frame (the poster under reduced motion). */
  function sync(run = wantRun) {
    wantRun = run;
    const go = alive && fontReady && run && inView && document.visibilityState === "visible";
    if (go && !raf) { last = 0; raf = requestAnimationFrame(tick); }
    if (!go && raf) { cancelAnimationFrame(raf); raf = 0; }
    if (!go && fontReady) {
      if ((motion.matches || !run) && drawn === 0 && !sought) t = latest.posterT ?? 0; // a stage that starts stopped shows its poster, or the time it was sought to
      frame(0);
    }
  }

  function resize(entry?: ResizeObserverEntry) {
    dpr = Math.min(2, devicePixelRatio || 1);
    const cssW = host!.clientWidth;
    // Exact device pixels when the observer has them and they agree with CSS size × DPR.
    const box = entry?.devicePixelContentBoxSize?.[0], w0 = Math.round(cssW * dpr), h0 = Math.round(host!.clientHeight * dpr);
    const exact = box && Math.abs(box.inlineSize - w0) <= 1 && Math.abs(box.blockSize - h0) <= 1;
    const [w, h] = exact ? [box.inlineSize, box.blockSize] : [w0, h0];
    if (w === W && h === H) return;
    [W, H] = [w, h];
    R.resize(W, H, dpr, cssW);
    if (fontReady) frame(0); // redraw at once: resizing clears the canvas, so waiting would flicker
  }

  /** The canvas's role, the labels over it and the button, kept in step with the options. */
  function chrome() {
    const p = latest, running = isRunning();
    const label = p.ariaLabel;
    if (label) { canvas.setAttribute("role", "img"); canvas.setAttribute("aria-label", label); canvas.removeAttribute("aria-hidden"); }
    else { canvas.removeAttribute("role"); canvas.removeAttribute("aria-label"); canvas.setAttribute("aria-hidden", "true"); }

    const callouts = p.annotate ? p.callouts ?? [] : [];
    const [ink, ink2] = R.backdrop.light ? ["#1B1A17", "#5F5B53"] : ["#E8E5DE", "#8C8982"];
    // A soft halo in the background colour keeps labels readable over bright glyphs or video.
    const halo = R.backdrop.css;
    const key = callouts.length || p.timer ? `${callouts.length}|${p.timer}|${p.caption}|${ink}|${halo}|${!!(p.readCallouts && p.ariaLabel)}` : "";
    if (key !== overlayKey) {
      overlayKey = key;
      overlay?.remove(); overlay = null;
      if (key) {
        const box = el("div", `position:absolute;inset:0;pointer-events:none;overflow:hidden;color:${ink};text-shadow:0 0 1px ${halo}, 0 0 2px ${halo}, 0 0 3px ${halo}, 0 0 6px ${halo}, 0 0 12px ${halo}`, p.readCallouts && p.ariaLabel ? {} : { "aria-hidden": "true" });
        const svg = document.createElementNS("http://www.w3.org/2000/svg", "svg");
        for (const [k, v] of Object.entries({ width: "100%", height: "100%", style: `position:absolute;inset:0;filter:drop-shadow(0 0 1.5px ${halo})`, "aria-hidden": "true" })) svg.setAttribute(k, v);
        for (let i = 0; i < callouts.length; i++) {
          const line = document.createElementNS("http://www.w3.org/2000/svg", "polyline");
          for (const [k, v] of Object.entries({ fill: "none", stroke: ink, "stroke-opacity": "0.6", "stroke-width": "1" })) line.setAttribute(k, v);
          svg.append(line);
        }
        box.append(svg);
        for (let i = 0; i < callouts.length; i++) {
          const node = el("div", LABEL_CSS, { "data-callout": "true" });
          node.append(el("span", "display:block"), el("span", `display:block;color:${ink2}`));
          box.append(node);
        }
        if (p.timer) {
          const timer = el("div", `${LABEL_CSS};top:auto;bottom:12px;left:12px`);
          timer.append(Object.assign(el("div", "font-size:20px;line-height:1.2;letter-spacing:0.01em", { "data-clock": "true" }), { textContent: "0:00.00" }));
          if (p.caption) timer.append(Object.assign(el("div", `color:${ink2};margin-top:4px`), { textContent: p.caption }));
          box.append(timer);
        }
        canvas.after(box);
        overlay = box;
        labelsAt = -1e9;
      }
    }

    const show = p.controls !== false && !p.paused;
    if (show && !button) {
      button = el("button", BUTTON_CSS, { type: "button" });
      button.addEventListener("click", () => (isRunning() ? (userPaused = true) : ((userPaused = false), (played = true)), refresh()));
      host!.append(button);
    }
    if (!show && button) { button.remove(); button = null; }
    if (button) {
      const word = running ? "Pause" : "Play";
      if (button.textContent !== word) { button.textContent = word; button.setAttribute("aria-label", `${word} animation`); }
    }
  }

  /** After any change: the labels and button, then start or stop the loop (a stopped stage redraws its frame). */
  function refresh() { chrome(); sync(isRunning()); }

  const ro = new ResizeObserver(([e]) => resize(e));
  const io = new IntersectionObserver(([e]) => { inView = e.isIntersecting; sync(); });
  const listeners = new AbortController(), on = { signal: listeners.signal, passive: true }; // one abort() removes them all
  const watchDpr = () => matchMedia(`(resolution: ${devicePixelRatio}dppx)`).addEventListener("change", () => { W = 0; resize(); watchDpr(); }, { ...on, once: true });
  const toCells = (e: PointerEvent) => {
    const b = host.getBoundingClientRect(), g = R.geometry();
    R.pointer.x = (((e.clientX - b.left) * dpr - g.ox) / g.px) * g.sx; R.pointer.y = (((e.clientY - b.top) * dpr - g.oy) / g.py) * g.sy;
  };
  document.addEventListener("visibilitychange", () => sync(), on);
  motion.addEventListener("change", refresh, on);
  // A font that arrives late (font-display: swap, or a glyphFont the page loads after the stage) redraws the glyphs.
  document.fonts.addEventListener("loadingdone", () => { R.refont(); if (alive && !raf && fontReady) frame(0); }, on);
  const live = () => latest.interactive !== false;
  host.addEventListener("pointermove", (e) => { if (live()) { toCells(e); R.pointer.inside = true; } }, on);
  host.addEventListener("pointerdown", (e) => { if (live()) { toCells(e); R.pointer.down = true; } }, on);
  host.addEventListener("pointerleave", () => { R.pointer.inside = false; }, on);
  addEventListener("pointerup", () => { R.pointer.down = false; }, on);
  watchDpr();
  ro.observe(host);
  io.observe(host);
  resize();
  const family = getComputedStyle(host).getPropertyValue("--ascii-font").trim() || "monospace";
  document.fonts.load(`16px ${family}`).catch(() => undefined).then(() => { if (!alive) return; fontReady = true; R.resize(W, H, dpr, host.clientWidth); sync(); });

  /** A seek before the font has loaded is kept, and drawn with the first frame. */
  const seek = (to: number) => { if (raf) return; t = Math.max(0, to); sought = true; if (fontReady) frame(0); };
  refresh();
  if (options.seek !== undefined) seek(options.seek);

  const api: Stage = {
    update(next) {
      const before = latest.seek;
      latest = { ...next, field: next.field ?? latest.field };
      refresh();
      if (latest.seek !== undefined && latest.seek !== before) seek(latest.seek);
    },
    pause() { userPaused = true; refresh(); },
    play() { userPaused = false; played = true; refresh(); },
    seek,
    destroy() {
      alive = false;
      cancelAnimationFrame(raf);
      clearTimeout(retry);
      ro.disconnect();
      io.disconnect();
      listeners.abort();
      overlay?.remove(); button?.remove();
      R.dispose();
      stages.delete(canvas);
    },
    text: () => R.text(),
    get running() { return isRunning(); },
  };
  stages.set(canvas, api);
  return api;
}
