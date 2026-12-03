package com.example.ui.theme

import androidx.compose.ui.graphics.Color

// =========================================================================
// DASMO CYBER CAPTURE — SWIGGY x UBER OBSIDIAN SUPER-APP DESIGN SYSTEM
// =========================================================================

// Core Super-App Tokens (Uber Obsidian + Uber Eats Emerald + Swiggy Orange)
val SuperCanvas = Color(0xFF0B0B0F)          // Deep matte obsidian canvas
val SuperRail = Color(0xFF121218)            // Navigation & sticky header bar
val SuperCard = Color(0xFF181820)            // Primary elevated card surface
val SuperCardElevated = Color(0xFF22222C)    // Interactive pills, controls, sheets
val SuperCardHover = Color(0xFF2A2A36)       // Pressed / hovered tile surface

val UberBlue = Color(0xFF276EF1)             // Uber primary action cobalt
val UberBlueHover = Color(0xFF3E7FF5)        // Lighter interactive cobalt
val UberBlueDim = Color(0x24276EF1)          // Tinted cobalt pill background

val UberEmerald = Color(0xFF06C167)          // Uber Eats connected / live emerald
val UberEmeraldDim = Color(0x2406C167)       // Emerald pill background

val SwiggyOrange = Color(0xFFFC8019)         // Swiggy accent / highlight / badge
val SwiggyOrangeDim = Color(0x24FC8019)      // Warm orange pill background

val UberCrimson = Color(0xFFE11900)          // Critical / live stop / error red
val UberCrimsonDim = Color(0x26E11900)       // Crimson tint background

val SuperBorder = Color(0x1FFFFFFF)          // Crisp subtle hairline divider
val SuperBorderSoft = Color(0x12FFFFFF)      // Whisper hairline divider

val SuperTextPrimary = Color(0xFFFFFFFF)     // High-contrast crisp white
val SuperTextSecondary = Color(0xFFA6ABB8)   // Muted slate secondary copy
val SuperTextMuted = Color(0xFF6B7180)       // Subtle metadata caption

// Unified Studio Tokens (mapped cleanly to the Super-App palette)
val StudioPrimary = UberBlue
val StudioPrimaryHover = UberBlueHover
val StudioPrimaryDim = UberBlueDim

val StudioAccent = SwiggyOrange
val StudioSuccess = UberEmerald
val StudioSuccessDim = UberEmeraldDim
val StudioDanger = UberCrimson
val StudioDangerDim = UberCrimsonDim
val StudioWarning = SwiggyOrange
val StudioWarningDim = SwiggyOrangeDim

val StudioDarkBg = SuperCanvas
val StudioDark = SuperRail
val StudioSurface = SuperCard
val StudioSurfaceElevated = SuperCardElevated
val StudioBorder = SuperBorder
val StudioBorderSubtle = SuperBorderSoft

val StudioTextPrimary = SuperTextPrimary
val StudioTextSecondary = SuperTextSecondary
val StudioTextMuted = SuperTextMuted

// Legacy Compatibility Aliases (preserved across existing screens & tests)
val CyberCyan = UberBlue
val CyberCyanDim = UberBlueDim
val CyberBlue = UberBlueHover
val CyberGreen = UberEmerald
val CyberRed = UberCrimson
val CyberAmber = SwiggyOrange
val CyberPurple = Color(0xFF7B61FF)

val CyberBlack = SuperCanvas
val CyberDark = SuperRail
val CyberDarkSurface = SuperCard
val CyberSurface = SuperCard
val CyberSurfaceVariant = SuperCardElevated
val CyberBorder = SuperBorder

val CyberTextPrimary = SuperTextPrimary
val CyberTextSecondary = SuperTextSecondary
val CyberTextMuted = SuperTextMuted
