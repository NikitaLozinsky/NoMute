package com.eddyizm.tempus.homemusic

import android.graphics.Outline
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Build
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.SeekBar
import com.eddyizm.tempus.R
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.color.MaterialColors

/**
 * Lightweight Obsidian + Violet Aurora visual helpers for the homemusic flavor.
 * Scrolling lists use pre-baked dithered radial drawables (zero per-frame blur cost);
 * static ambient orbs optionally layer RenderEffect blur on API 31+ with safe fallback on older APIs.
 */
object AuroraGlow {
    @JvmStatic
    fun applyAmbientBlur(view: View?, radiusDp: Float = 28f) {
        if (view == null || !HubConfig.isEnabled()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val radiusPx = (radiusDp * view.resources.displayMetrics.density).coerceAtLeast(1f)
            view.setRenderEffect(RenderEffect.createBlurEffect(radiusPx, radiusPx, Shader.TileMode.CLAMP))
        }
    }

    @JvmStatic
    fun clipRounded(view: View?, radiusDp: Float) {
        if (view == null || !HubConfig.isEnabled()) return
        val radiusPx = radiusDp * view.resources.displayMetrics.density
        view.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(target: View, outline: Outline) {
                outline.setRoundRect(0, 0, target.width, target.height, radiusPx)
            }
        }
        view.clipToOutline = true
    }

    @JvmStatic
    fun styleMiniPlayer(headerRoot: View?, coverView: View?, seekBar: SeekBar?) {
        if (headerRoot == null || !HubConfig.isEnabled()) return
        headerRoot.setBackgroundResource(R.drawable.bg_aurora_mini_player)
        clipRounded(coverView, 8f)
        if (seekBar != null) {
            val primary = MaterialColors.getColor(seekBar, androidx.appcompat.R.attr.colorPrimary)
            val outline = MaterialColors.getColor(seekBar, com.google.android.material.R.attr.colorOutline)
            seekBar.progressTintList = android.content.res.ColorStateList.valueOf(primary)
            seekBar.progressBackgroundTintList = android.content.res.ColorStateList.valueOf(outline)
            (seekBar.progressDrawable as? LayerDrawable)?.findDrawableByLayerId(android.R.id.background)?.alpha = 180
        }
    }

    @JvmStatic
    fun styleFullPlayer(controllerRoot: View?, ambientOrb: View?) {
        if (controllerRoot == null || !HubConfig.isEnabled()) return
        controllerRoot.setBackgroundResource(R.drawable.bg_aurora_player_backdrop)
        if (ambientOrb != null) {
            ambientOrb.visibility = View.VISIBLE
            applyAmbientBlur(ambientOrb, 32f)
        }
    }

    @JvmStatic
    fun styleBottomNav(bottomNav: BottomNavigationView?) {
        if (bottomNav == null || !HubConfig.isEnabled()) return
        val bg = MaterialColors.getColor(bottomNav, com.google.android.material.R.attr.colorSurfaceContainerLow)
        val border = MaterialColors.getColor(bottomNav, com.google.android.material.R.attr.colorOutline)
        val hairlinePx = (bottomNav.resources.displayMetrics.density).toInt().coerceAtLeast(1)
        val layered = LayerDrawable(arrayOf(ColorDrawable(border), ColorDrawable(bg))).apply {
            setLayerInset(1, 0, hairlinePx, 0, 0)
        }
        bottomNav.background = layered
    }
}
