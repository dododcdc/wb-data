"use client";
// asciiui-stage v1.1.1
// AsciiUI · AsciiStage runtime · https://asciiui.site/animations
// MIT licence. Free for personal and commercial use. No credit needed.

/**
 * AsciiStage: the React wrapper around the engine in core.ts (createStage). React only.
 * It renders the box and the canvas; the engine draws, runs the loop and adds the labels and the Pause button.
 */
import { useEffect, useRef } from "react";
import { createStage, type AsciiStageProps, type Stage } from "./core";

export {
  ASCIIUI_CORE, PALETTES, PRESETS, STYLES, createRenderer, createStage, ease, pieceStage, v3,
} from "./core";
export type {
  AsciiStageProps, Callout, FieldContext, Geometry, PaletteName, PaletteSpec, PieceProps, Pointer, PresetName, PresetProps,
  Sdf, Stage, StageOptions, StageStats, StyleName, StyleSpec, Vec3,
} from "./core";

export function AsciiStage(props: AsciiStageProps) {
  const canvas = useRef<HTMLCanvasElement>(null);
  const stage = useRef<Stage | null>(null);
  const latest = useRef(props);

  useEffect(() => {
    const s = createStage(canvas.current!, latest.current.field, latest.current);
    stage.current = s;
    return () => { s.destroy(); stage.current = null; };
  }, []);
  // Hand the newest props to the stage after every render, without restarting it.
  // (Declared after the setup effect so the stage exists when this first runs.)
  useEffect(() => {
    latest.current = props;
    stage.current?.update(props);
  });

  return (
    <div className={props.className} style={{ position: "relative", width: "100%", height: "100%", touchAction: "pan-y", background: props.background }}>
      <canvas ref={canvas} style={{ display: "block", width: "100%", height: "100%" }} />
    </div>
  );
}
