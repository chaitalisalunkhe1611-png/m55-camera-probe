package com.m55.camera.ui

/**
 * Debug counters for the pass-7 "zero root/preview-host recompositions
 * during dial drag" target (design §6). Deliberately plain vars, not
 * snapshot state: they are incremented from `SideEffect`/draw blocks, and
 * reading them must never itself trigger recomposition loops. The DBG chip
 * in the tools row snapshots them on demand.
 */
object RecompositionProbe {
    @Volatile var root: Int = 0
    @Volatile var previewHost: Int = 0
    @Volatile var dialDraws: Int = 0
}
