package app.castpanel.ui.theme

import androidx.compose.ui.graphics.Color

// Design tokens from PLAN.md §4.1 / Appendix A.
// Re-implemented from the visual reference only; no BitChord source copied.

// Dark (default). BitChord home/player sits on pure black; cards and
// floating chrome use SurfaceVariant above it.
val Surface = Color(0xFF000000)
val SurfaceVariant = Color(0xFF1C1C1E)
val OnSurface = Color.White
val OnSurfaceVar = Color(0xFF8E8E93)
val Outline = Color(0xFF2C2C2E)

// Light (optional)
val SurfaceLight = Color(0xFFF7F7F9)
val SurfaceVarLight = Color(0xFFF2F2F7)
val OnSurfaceLight = Color.Black
val OnSurfaceVarL = Color(0xFF6E6E73)
val OutlineLight = Color(0xFFE5E5EA)

// Accent: use sparingly — live dot, cast-active ring, destructive.
val AccentRed = Color(0xFFFA2D48)

// Ready dot is NEUTRAL white (M1 gate note): red stays reserved for the
// live/casting state, grey for offline. No green anywhere.
val ReadyNeutral = Color(0xFFFFFFFF)
