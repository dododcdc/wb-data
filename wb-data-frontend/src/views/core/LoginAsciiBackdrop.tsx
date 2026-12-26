import { useEffect, useRef } from 'react';

interface LoginAsciiBackdropProps {
    paused: boolean;
}

type Rgb = readonly [number, number, number];
type MutableRgb = [number, number, number];

const RAMP = ' .:;+*o%#@';
const TARGET_FPS = 30;
const FRAME_INTERVAL_MS = 1000 / TARGET_FPS;
const POSTER_TIME = 4.2;

const LIGHT_PALETTE = {
    paperDot: [198, 184, 172] as Rgb,
    arc: [184, 166, 152] as Rgb,
    silk: [178, 158, 144] as Rgb,
    silkCrest: [132, 108, 92] as Rgb,
    glass: [164, 136, 118] as Rgb,
    rim: [104, 74, 58] as Rgb,
    terracotta: [217, 119, 87] as Rgb, // WB-Data --color-brand
    amber: [236, 148, 86] as Rgb,
    deep: [176, 74, 38] as Rgb,
    highlight: [248, 245, 240] as Rgb,
};

const DARK_PALETTE = {
    paperDot: [92, 84, 76] as Rgb,
    arc: [122, 108, 96] as Rgb,
    silk: [118, 100, 88] as Rgb,
    silkCrest: [168, 142, 124] as Rgb,
    glass: [174, 146, 128] as Rgb,
    rim: [236, 224, 212] as Rgb,
    terracotta: [232, 136, 98] as Rgb,
    amber: [245, 170, 108] as Rgb,
    deep: [198, 92, 54] as Rgb,
    highlight: [255, 248, 242] as Rgb,
};

const clamp = (v: number, lo = 0, hi = 1) => (v < lo ? lo : v > hi ? hi : v);
const smoothstep = (e0: number, e1: number, x: number) => {
    const t = clamp((x - e0) / (e1 - e0));
    return t * t * (3 - 2 * t);
};
const writeRgb = (out: MutableRgb, src: Rgb) => {
    out[0] = src[0];
    out[1] = src[1];
    out[2] = src[2];
};
const mixRgbInto = (out: MutableRgb, a: Rgb, b: Rgb, k: number) => {
    out[0] = a[0] + (b[0] - a[0]) * k;
    out[1] = a[1] + (b[1] - a[1]) * k;
    out[2] = a[2] + (b[2] - a[2]) * k;
};
const hash2 = (x: number, y: number) => {
    const h = Math.sin(x * 127.1 + y * 311.7) * 43758.5453123;
    return h - Math.floor(h);
};

interface RotationState {
    cosTilt: number;
    sinTilt: number;
    cosSpin: number;
    sinSpin: number;
    cosLean: number;
    sinLean: number;
    phaseTime: number;
}

const TORUS_MAJOR = 0.215;
const TORUS_MINOR = 0.094;

// Scratch buffers reused across the 30 FPS inner cell loop to avoid per-cell allocations
const localPointScratch: [number, number, number] = [0, 0, 0];
const colorScratch: MutableRgb = [0, 0, 0];
const warmScratch: MutableRgb = [0, 0, 0];

function writeRingLocal(
    x: number,
    y: number,
    z: number,
    rot: RotationState,
    out: [number, number, number],
): void {
    // Rotate about Z (lean), then X (tilt), then Y (spin).
    const x1 = x * rot.cosLean - y * rot.sinLean;
    const y1 = x * rot.sinLean + y * rot.cosLean;
    const y2 = y1 * rot.cosTilt - z * rot.sinTilt;
    const z2 = y1 * rot.sinTilt + z * rot.cosTilt;
    out[0] = x1 * rot.cosSpin + z2 * rot.sinSpin;
    out[1] = y2;
    out[2] = -x1 * rot.sinSpin + z2 * rot.cosSpin;
}

function torusSdf(x: number, y: number, z: number, rot: RotationState): number {
    writeRingLocal(x, y, z, rot, localPointScratch);
    const lx = localPointScratch[0];
    const ly = localPointScratch[1];
    const lz = localPointScratch[2];
    const theta = Math.atan2(lz, lx);
    const ringRadiusDelta = Math.hypot(lx, lz) - TORUS_MAJOR;
    const breathingTube = TORUS_MINOR * (
        1
        + 0.28 * Math.sin(2 * theta + rot.phaseTime * 0.55)
        + 0.1 * Math.sin(3 * theta - rot.phaseTime * 0.35)
    );
    return Math.hypot(ringRadiusDelta, ly) - breathingTube;
}

function buildGlyphAtlas(cellW: number, cellH: number, fontFamily: string): HTMLCanvasElement {
    const atlas = document.createElement('canvas');
    atlas.width = cellW * RAMP.length;
    atlas.height = cellH;
    const ctx = atlas.getContext('2d');
    if (!ctx) return atlas;

    const fontSize = Math.max(6, Math.round(cellH * 0.86));
    ctx.font = `400 ${fontSize}px ${fontFamily}`;
    ctx.fillStyle = '#ffffff';
    ctx.textAlign = 'center';
    ctx.textBaseline = 'middle';

    for (let i = 1; i < RAMP.length; i++) {
        ctx.fillText(RAMP[i], i * cellW + cellW * 0.5, cellH * 0.52);
    }
    return atlas;
}

function supportsCanvasBackdrop(): boolean {
    if (typeof window === 'undefined' || typeof document === 'undefined') return false;
    if (typeof ResizeObserver === 'undefined' || typeof MutationObserver === 'undefined') {
        return false;
    }
    try {
        return Boolean(document.createElement('canvas').getContext('2d'));
    } catch {
        return false;
    }
}

export function LoginAsciiBackdrop({ paused }: LoginAsciiBackdropProps) {
    const canvasRef = useRef<HTMLCanvasElement | null>(null);
    const pausedRef = useRef(paused);
    const syncLoopRef = useRef<(() => void) | null>(null);
    pausedRef.current = paused;

    useEffect(() => {
        if (!supportsCanvasBackdrop()) return;
        const canvas = canvasRef.current;
        if (!canvas) return;
        const mainCtx = canvas.getContext('2d');
        if (!mainCtx) return;

        // Offscreen buffers: glyph mask canvas + 1px-per-cell color tint canvas
        const maskCanvas = document.createElement('canvas');
        const maskCtx = maskCanvas.getContext('2d');
        const colorCanvas = document.createElement('canvas');
        const colorCtx = colorCanvas.getContext('2d');
        if (!maskCtx || !colorCtx) return;

        let width = 0;
        let height = 0;
        let dpr = 1;
        let cols = 0;
        let rows = 0;
        let cellW = 5;
        let cellH = 9;
        let atlas: HTMLCanvasElement | null = null;
        let colorImg: ImageData | null = null;
        let hasRendered = false;

        let isDark = document.documentElement.classList.contains('dark');
        let alive = true;
        let rafId = 0;
        let lastFrameAt = 0;
        let elapsed = pausedRef.current ? POSTER_TIME : 2.6;
        let spinAngle = elapsed * 0.24;
        let leanX = 0;
        let leanY = 0;
        let pointerX = 0.64;
        let pointerY = 0.45;
        let pointerInside = false;

        const rot: RotationState = {
            cosTilt: 1,
            sinTilt: 0,
            cosSpin: 1,
            sinSpin: 0,
            cosLean: 1,
            sinLean: 0,
            phaseTime: 0,
        };

        const readFont = () => {
            const raw = getComputedStyle(canvas).getPropertyValue('--ascii-font').trim();
            return raw || "ui-monospace, 'SFMono-Regular', Menlo, Consolas, monospace";
        };

        const resize = (): boolean => {
            const rect = canvas.getBoundingClientRect();
            const cssW = Math.floor(rect.width);
            const cssH = Math.floor(rect.height);
            if (cssW < 1 || cssH < 1) return false;

            const nextDpr = Math.min(window.devicePixelRatio || 1, 2);
            const nextW = Math.round(cssW * nextDpr);
            const nextH = Math.round(cssH * nextDpr);
            if (nextW === width && nextH === height && nextDpr === dpr) return false;

            dpr = nextDpr;
            width = nextW;
            height = nextH;
            canvas.width = width;
            canvas.height = height;
            maskCanvas.width = width;
            maskCanvas.height = height;

            // Fine print-engraving glyph density (~280-320 cols on 1440px desktop)
            const targetCols = clamp(Math.round(cssW / 4.5), 88, 320);
            cellW = Math.max(3, Math.floor(width / targetCols));
            cellH = Math.max(6, Math.round(cellW * 1.82));
            cols = Math.max(1, Math.ceil(width / cellW));
            rows = Math.max(1, Math.ceil(height / cellH));

            colorCanvas.width = cols;
            colorCanvas.height = rows;
            colorImg = colorCtx.createImageData(cols, rows);
            atlas = buildGlyphAtlas(cellW, cellH, readFont());
            return true;
        };

        const renderFrame = (dt: number) => {
            if (!atlas || !colorImg || cols < 1 || rows < 1) return;
            hasRendered = true;

            const pal = isDark ? DARK_PALETTE : LIGHT_PALETTE;
            const aspect = (cols * cellW) / Math.max(1, rows * cellH);
            const isLandscape = aspect > 1.05;

            // True aspect-preserving coordinate space so the torus stays perfectly round on all viewports
            const ringNx = isLandscape ? 0.64 : 0.5;
            const ringNy = isLandscape ? 0.44 : 0.42;
            const worldScale = isLandscape ? 1.0 : 1.0 / Math.max(0.58, aspect);

            spinAngle += dt * 0.24;
            const targetLeanX = pointerInside ? clamp((pointerX - ringNx) * 0.65, -0.32, 0.32) : 0;
            const targetLeanY = pointerInside ? clamp((pointerY - ringNy) * 0.55, -0.26, 0.26) : 0;
            const smooth = dt > 0 ? Math.min(1, dt * 2.4) : 0;
            leanX += (targetLeanX - leanX) * smooth;
            leanY += (targetLeanY - leanY) * smooth;

            const tiltAngle = 0.92 + 0.07 * Math.sin(elapsed * 0.28) + leanY;
            const leanAngle = 0.34 + leanX;
            rot.cosTilt = Math.cos(tiltAngle);
            rot.sinTilt = Math.sin(tiltAngle);
            rot.cosSpin = Math.cos(spinAngle);
            rot.sinSpin = Math.sin(spinAngle);
            rot.cosLean = Math.cos(leanAngle);
            rot.sinLean = Math.sin(leanAngle);
            rot.phaseTime = elapsed * 0.7;

            const bob = 0.011 * Math.sin(elapsed * 0.72);
            const glowPulse = 1.08 + 0.14 * Math.sin(elapsed * 1.15);

            maskCtx.clearRect(0, 0, width, height);
            const pxData = colorImg.data;
            const maxRamp = RAMP.length - 1;
            const aspectClamped = Math.max(aspect, 1);

            for (let y = 0; y < rows; y++) {
                const ny = (y + 0.5) / rows;
                const drawY = y * cellH;

                for (let x = 0; x < cols; x++) {
                    const nx = (x + 0.5) / cols;
                    const idx = (y * cols + x) * 4;

                    // Aspect-true local coordinates centered on the ring
                    const lx = (nx - ringNx) * aspect * worldScale;
                    const ly = (ny - ringNy - bob) * worldScale;
                    const scaledX = nx * aspectClamped;

                    let intensity = 0;
                    let alpha = 0;
                    writeRgb(colorScratch, pal.paperDot);
                    let hitRing = false;

                    // 1. Raymarch the floating sculpted glass torus
                    if (Math.abs(lx) < 0.38 && Math.abs(ly) < 0.38) {
                        let z = -0.45;
                        let hitDist = 0;
                        for (let step = 0; step < 34; step++) {
                            const d = torusSdf(lx, ly, z, rot);
                            if (d < 0.0018) {
                                hitRing = true;
                                hitDist = d;
                                break;
                            }
                            z += d * 0.85;
                            if (z > 0.45) break;
                        }

                        if (hitRing) {
                            // Capture local hit point before gradient evaluations overwrite localPointScratch
                            const px = localPointScratch[0];
                            const py = localPointScratch[1];
                            const pz = localPointScratch[2];

                            const eps = 0.0025;
                            let nrmX = torusSdf(lx + eps, ly, z, rot) - hitDist;
                            let nrmY = torusSdf(lx, ly + eps, z, rot) - hitDist;
                            let nrmZ = torusSdf(lx, ly, z + eps, rot) - hitDist;
                            const nLen = Math.hypot(nrmX, nrmY, nrmZ) || 1;
                            nrmX /= nLen;
                            nrmY /= nLen;
                            nrmZ /= nLen;

                            const theta = Math.atan2(pz, px);
                            const cosTheta = Math.cos(theta);
                            const sinTheta = Math.sin(theta);
                            const ox = px - TORUS_MAJOR * cosTheta;
                            const oz = pz - TORUS_MAJOR * sinTheta;
                            const oLen = Math.hypot(ox, py, oz) || 1;
                            const innerFacing = -(ox * cosTheta + oz * sinTheta) / oLen;
                            const underFacing = py / oLen;

                            const facing = Math.abs(nrmZ);
                            const fresnel = Math.pow(1 - facing, 2.2);
                            const specular = Math.exp(-(((nrmX + 0.35) ** 2 + (nrmY + 0.55) ** 2) / 0.02));
                            const coreGlow = clamp(
                                glowPulse
                                * (smoothstep(-0.45, 0.72, innerFacing) * 1.15 + 0.38 * smoothstep(0, 1, underFacing))
                                * (0.58 + 0.42 * facing),
                            );

                            if (specular > 0.48) {
                                writeRgb(colorScratch, pal.highlight);
                                intensity = 0.25;
                                alpha = isDark ? 0.88 : 0.4;
                            } else if (fresnel > 0.42) {
                                writeRgb(colorScratch, pal.rim);
                                intensity = 0.88;
                                alpha = 0.88;
                            } else {
                                mixRgbInto(warmScratch, pal.glass, pal.terracotta, clamp(coreGlow * 1.3));
                                mixRgbInto(colorScratch, warmScratch, pal.deep, smoothstep(0.6, 1, coreGlow) * 0.52);
                                intensity = clamp(0.32 + 0.54 * coreGlow + 0.32 * fresnel);
                                alpha = clamp(0.62 + 0.34 * (coreGlow + fresnel));
                            }
                        }
                    }

                    // 2. Flowing warm silk contours & reflected terracotta light pool below the ring
                    if (!hitRing) {
                        const wave1 = 0.74 + 0.055 * Math.sin(scaledX * 1.85 + elapsed * 0.22) - 0.06 * smoothstep(0.45, 1.65, scaledX);
                        const wave2 = 0.85 + 0.042 * Math.sin(scaledX * 2.5 - elapsed * 0.18 + 1.1);
                        const wave3 = 0.94 + 0.028 * Math.sin(scaledX * 3.2 + elapsed * 0.24 + 2.2);

                        if (ny > wave1) {
                            const band = ny > wave3 ? 2 : ny > wave2 ? 1 : 0;
                            const edgeDist = Math.min(Math.abs(ny - wave1), Math.abs(ny - wave2), Math.abs(ny - wave3));
                            const isCrest = edgeDist < 0.0065;
                            const fold = 0.5 + 0.5 * Math.sin((ny - wave1) * 28 + scaledX * 2.1);
                            const lightPool = Math.exp(
                                -((lx / 0.38) ** 2) - (((ny - 0.83) / 0.05) ** 2),
                            ) * glowPulse;

                            if (lightPool > 0.14) {
                                mixRgbInto(colorScratch, pal.amber, pal.terracotta, clamp(lightPool));
                                intensity = clamp(0.28 + 0.56 * lightPool);
                                alpha = clamp(0.46 + 0.48 * lightPool);
                            } else {
                                if (isCrest) {
                                    writeRgb(colorScratch, pal.silkCrest);
                                } else {
                                    mixRgbInto(colorScratch, pal.silk, pal.silkCrest, band * 0.26);
                                }
                                intensity = clamp(0.18 + 0.1 * band + 0.12 * fold + (isCrest ? 0.4 : 0));
                                alpha = isCrest ? 0.68 : 0.4 + 0.08 * band;
                            }
                        } else {
                            // 3. Minimal editorial atmosphere: single gossamer orbital arc + subtle paper grain
                            const arcDist = Math.abs(Math.hypot(lx - 0.04, ny - 1.44) - 1.3);
                            if (arcDist < 0.0032 && lx > -0.52 && lx < 0.62) {
                                writeRgb(colorScratch, pal.arc);
                                intensity = 0.36;
                                alpha = 0.48;
                            } else {
                                const ringShadow = Math.exp(
                                    -((lx / 0.28) ** 2) - (((ny - 0.79) / 0.032) ** 2),
                                );
                                const grain = hash2(x, y);
                                if (ringShadow > 0.12) {
                                    mixRgbInto(colorScratch, pal.paperDot, pal.deep, ringShadow * 0.45);
                                    intensity = clamp(0.16 + 0.38 * ringShadow);
                                    alpha = clamp(0.3 + 0.44 * ringShadow);
                                } else if (grain > 0.78) {
                                    writeRgb(colorScratch, pal.paperDot);
                                    intensity = 0.12 + 0.08 * ((grain - 0.78) / 0.22);
                                    alpha = 0.32;
                                }
                            }
                        }
                    }

                    // Smooth natural fade on the far left so the form breathes cleanly with zero seam
                    if (isLandscape) {
                        const leftQuiet = smoothstep(0.18, 0.42, nx);
                        alpha *= 0.1 + 0.9 * leftQuiet;
                    }

                    const glyphIndex = alpha > 0.02 ? Math.round(clamp(intensity) * maxRamp) : 0;
                    if (glyphIndex > 0) {
                        maskCtx.drawImage(atlas, glyphIndex * cellW, 0, cellW, cellH, x * cellW, drawY, cellW, cellH);
                        pxData[idx] = Math.round(colorScratch[0]);
                        pxData[idx + 1] = Math.round(colorScratch[1]);
                        pxData[idx + 2] = Math.round(colorScratch[2]);
                        pxData[idx + 3] = Math.round(clamp(alpha) * 255);
                    } else {
                        pxData[idx + 3] = 0;
                    }
                }
            }

            // Composite: tint all drawn glyphs in one pass using the 1px-per-cell color buffer
            colorCtx.putImageData(colorImg, 0, 0);
            mainCtx.clearRect(0, 0, width, height);
            mainCtx.globalCompositeOperation = 'source-over';
            mainCtx.drawImage(maskCanvas, 0, 0);
            mainCtx.globalCompositeOperation = 'source-in';
            mainCtx.imageSmoothingEnabled = false;
            mainCtx.drawImage(colorCanvas, 0, 0, cols, rows, 0, 0, cols * cellW, rows * cellH);
            mainCtx.globalCompositeOperation = 'source-over';
        };

        const tick = (now: number) => {
            if (!alive) return;
            if (pausedRef.current || document.visibilityState !== 'visible') {
                rafId = 0;
                return;
            }
            rafId = requestAnimationFrame(tick);
            if (lastFrameAt && now - lastFrameAt < FRAME_INTERVAL_MS - 1) return;
            const dt = lastFrameAt ? Math.min((now - lastFrameAt) / 1000, 0.1) : 0;
            lastFrameAt = now;
            elapsed += dt;
            renderFrame(dt);
        };

        const syncLoop = () => {
            const visible = document.visibilityState === 'visible';
            const shouldRun = alive && !pausedRef.current && visible;
            if (shouldRun && !rafId) {
                lastFrameAt = 0;
                rafId = requestAnimationFrame(tick);
            } else if (!shouldRun && rafId) {
                cancelAnimationFrame(rafId);
                rafId = 0;
            }
            if (!shouldRun && visible && !hasRendered) {
                renderFrame(0);
            }
        };

        const onPointerMove = (e: PointerEvent) => {
            pointerX = e.clientX / Math.max(1, window.innerWidth);
            pointerY = e.clientY / Math.max(1, window.innerHeight);
            pointerInside = true;
        };
        const onPointerLeave = () => {
            pointerInside = false;
        };

        const ro = new ResizeObserver(() => {
            if (resize() && document.visibilityState === 'visible') {
                renderFrame(0);
            }
        });
        ro.observe(canvas);

        const themeObserver = new MutationObserver(() => {
            const nextDark = document.documentElement.classList.contains('dark');
            if (nextDark !== isDark) {
                isDark = nextDark;
                if (document.visibilityState === 'visible') {
                    renderFrame(0);
                }
            }
        });
        themeObserver.observe(document.documentElement, { attributes: true, attributeFilter: ['class'] });

        // Rebuild glyph atlas once web fonts finish loading
        document.fonts?.ready?.then(() => {
            if (!alive || !atlas) return;
            atlas = buildGlyphAtlas(cellW, cellH, readFont());
            if (document.visibilityState === 'visible') {
                renderFrame(0);
            }
        });

        document.addEventListener('visibilitychange', syncLoop);
        window.addEventListener('pointermove', onPointerMove, { passive: true });
        document.documentElement.addEventListener('pointerleave', onPointerLeave, { passive: true });
        window.addEventListener('blur', onPointerLeave);

        syncLoopRef.current = syncLoop;
        if (resize() && document.visibilityState === 'visible') {
            renderFrame(0);
        }
        syncLoop();

        return () => {
            alive = false;
            syncLoopRef.current = null;
            cancelAnimationFrame(rafId);
            ro.disconnect();
            themeObserver.disconnect();
            document.removeEventListener('visibilitychange', syncLoop);
            window.removeEventListener('pointermove', onPointerMove);
            document.documentElement.removeEventListener('pointerleave', onPointerLeave);
            window.removeEventListener('blur', onPointerLeave);
        };
    }, []);

    useEffect(() => {
        syncLoopRef.current?.();
    }, [paused]);

    return (
        <div className="login-backdrop" aria-hidden="true">
            <canvas ref={canvasRef} className="login-backdrop-stage" />
        </div>
    );
}
