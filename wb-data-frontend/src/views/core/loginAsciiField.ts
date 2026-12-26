export type Rgb = readonly [number, number, number];

export interface BackdropPalette {
    readonly paperDot: Rgb;
    readonly arc: Rgb;
    readonly silk: Rgb;
    readonly silkCrest: Rgb;
    readonly glass: Rgb;
    readonly rim: Rgb;
    readonly terracotta: Rgb;
    readonly amber: Rgb;
    readonly deep: Rgb;
    readonly highlight: Rgb;
}

export interface TorusOrientation {
    readonly tiltCos: number;
    readonly tiltSin: number;
    readonly spinCos: number;
    readonly spinSin: number;
    readonly leanCos: number;
    readonly leanSin: number;
    readonly breathPhase: number;
}

export interface LocalPoint3D {
    x: number;
    y: number;
    z: number;
}

export const LIGHT_PALETTE: BackdropPalette = {
    paperDot: [198, 184, 172],
    arc: [184, 166, 152],
    silk: [178, 158, 144],
    silkCrest: [132, 108, 92],
    glass: [164, 136, 118],
    rim: [104, 74, 58],
    terracotta: [217, 119, 87], // WB-Data --color-brand
    amber: [236, 148, 86],
    deep: [176, 74, 38],
    highlight: [248, 245, 240],
};

export const DARK_PALETTE: BackdropPalette = {
    paperDot: [92, 84, 76],
    arc: [122, 108, 96],
    silk: [118, 100, 88],
    silkCrest: [168, 142, 124],
    glass: [174, 146, 128],
    rim: [236, 224, 212],
    terracotta: [232, 136, 98],
    amber: [245, 170, 108],
    deep: [198, 92, 54],
    highlight: [255, 248, 242],
};

export const TORUS_MAJOR_RADIUS = 0.215;
export const TORUS_MINOR_RADIUS = 0.094;

export function clamp(value: number, lo = 0, hi = 1): number {
    return value < lo ? lo : value > hi ? hi : value;
}

export function smoothstep(edge0: number, edge1: number, x: number): number {
    const t = clamp((x - edge0) / (edge1 - edge0));
    return t * t * (3 - 2 * t);
}

export function hash2(x: number, y: number): number {
    const h = Math.sin(x * 127.1 + y * 311.7) * 43758.5453123;
    return h - Math.floor(h);
}

/**
 * Smoothly approaches target pointer lean over dt seconds.
 * When dt <= 0 (initial still frame, pause, or first resume frame), holds the
 * current pose instead of snapping abruptly toward the cursor.
 */
export function stepPointerLean(current: number, target: number, dt: number): number {
    if (dt <= 0) return current;
    const factor = Math.min(1, dt * 2.4);
    return current + (target - current) * factor;
}

export function computeTorusOrientation(
    elapsed: number,
    spinAngle: number,
    leanX: number,
    leanY: number,
): TorusOrientation {
    const tiltAngle = 0.92 + 0.07 * Math.sin(elapsed * 0.28) + leanY;
    const leanAngle = 0.34 + leanX;
    return {
        tiltCos: Math.cos(tiltAngle),
        tiltSin: Math.sin(tiltAngle),
        spinCos: Math.cos(spinAngle),
        spinSin: Math.sin(spinAngle),
        leanCos: Math.cos(leanAngle),
        leanSin: Math.sin(leanAngle),
        breathPhase: elapsed * 0.7,
    };
}

/** Transforms world-space coordinates into the torus local frame without allocating. */
export function transformToRingLocal(
    x: number,
    y: number,
    z: number,
    orientation: TorusOrientation,
    out: LocalPoint3D,
): void {
    // Rotate about Z (lean), then X (tilt), then Y (spin).
    const x1 = x * orientation.leanCos - y * orientation.leanSin;
    const y1 = x * orientation.leanSin + y * orientation.leanCos;
    const y2 = y1 * orientation.tiltCos - z * orientation.tiltSin;
    const z2 = y1 * orientation.tiltSin + z * orientation.tiltCos;
    out.x = x1 * orientation.spinCos + z2 * orientation.spinSin;
    out.y = y2;
    out.z = -x1 * orientation.spinSin + z2 * orientation.spinCos;
}

const SCRATCH_LOCAL: LocalPoint3D = { x: 0, y: 0, z: 0 };

/** Signed distance to the sculpted, gently breathing 3D torus. */
export function torusSdf(x: number, y: number, z: number, orientation: TorusOrientation): number {
    transformToRingLocal(x, y, z, orientation, SCRATCH_LOCAL);
    const theta = Math.atan2(SCRATCH_LOCAL.z, SCRATCH_LOCAL.x);
    const ringDist = Math.hypot(SCRATCH_LOCAL.x, SCRATCH_LOCAL.z) - TORUS_MAJOR_RADIUS;
    const breathingTube = TORUS_MINOR_RADIUS * (
        1
        + 0.28 * Math.sin(2 * theta + orientation.breathPhase * 0.55)
        + 0.1 * Math.sin(3 * theta - orientation.breathPhase * 0.35)
    );
    return Math.hypot(ringDist, SCRATCH_LOCAL.y) - breathingTube;
}
