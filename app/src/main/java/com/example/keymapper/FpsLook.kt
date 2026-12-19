package com.example.keymapper

import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

interface LookSink {
    fun down(id: Int, x: Float, y: Float): Boolean
    fun move(id: Int, x: Float, y: Float)
    fun up(id: Int, x: Float, y: Float)
}

interface LookClock {
    fun now(): Long
    fun post(delayMs: Long, r: Runnable)
    fun cancel(r: Runnable)
}

class FpsLook(private val sink: LookSink, private val clock: LookClock) {
    companion object {
        const val ID_A = 9
        const val ID_B = 10
        const val GAP_MS = 16L          // Jeda 1 frame penuh saat recenter agar kamera tidak loncat
        const val FIRE_SWITCH_MS = 18L  // Jeda transisi Look <-> Tombol Tembak agar FF bisa drag headshot
        const val IDLE_MS = 650L        // Reset hanya saat mouse benar-benar diam (tidak ganggu tracking aim)
        const val IDLE_MIN_FRAC = 0.72f // Reset saat diam hanya jika posisi jari sudah >72% mendekati batas
        const val GAP_MAX_MS = 80L      // Pengaman anti-macet
    }

    // ---- konfigurasi (diisi OverlayService) ----
    var lookX = 0f
    var lookY = 0f
    var fireX = 0f
    var fireY = 0f
    var fireEnabled = false
    var sensX = 1f
    var sensY = 1f
    var screenW = 0
    var screenH = 0
    var margin = 20f

    // ---- keadaan ----
    var active = false
        private set
    var firing = false
        private set
    private var id = -1
    private var px = 0f
    private var py = 0f
    private var gap = false
    private var gapAt = 0L
    private var pendX = 0f
    private var pendY = 0f
    private var nextId = ID_A
    private val regrabTask = Runnable { regrab() }
    private val idleTask = Runnable { idleCheck() }
    private var idlePosted = false
    private var lastDeltaAt = 0L

    val fingerDown: Boolean get() = id >= 0
    val pendingX: Float get() = pendX
    val pendingY: Float get() = pendY
    val fingerX: Float get() = px
    val fingerY: Float get() = py
    val inGap: Boolean get() = gap

    fun ownsFire(): Boolean = active && fireEnabled

    private fun ax(): Float = if (firing) fireX else lookX
    private fun ay(): Float = if (firing) fireY else lookY

    private fun reach(): Float {
        val base = if (screenW > 0 && screenH > 0) min(screenW, screenH).toFloat() else 1080f
        return if (firing) max(0.38f * base, 240f) else max(0.48f * base, 320f)
    }

    fun setActive(on: Boolean) {
        if (on == active) return
        if (!on) release()
        active = on
    }

    fun reset() {
        release()
        active = false
    }

    fun configChanged() {
        if (firing && !(active && fireEnabled)) {
            cancelIdle()
            clock.cancel(regrabTask)
            gap = false; pendX = 0f; pendY = 0f
            if (id >= 0) { sink.up(id, px, py); id = -1 }
            firing = false
        }
    }

    private fun cancelIdle() {
        clock.cancel(idleTask)
        idlePosted = false
    }

    private fun release() {
        cancelIdle()
        clock.cancel(regrabTask)
        if (id >= 0) { sink.up(id, px, py); id = -1 }
        gap = false
        firing = false
        pendX = 0f; pendY = 0f
    }

    fun fire(down: Boolean) {
        if (!ownsFire()) return
        if (down) {
            if (firing) return
            cancelIdle()
            clock.cancel(regrabTask)
            // Nol-kan sisa gerakan saat klik tembak agar kamera tidak mental ke langit
            pendX = 0f; pendY = 0f
            val hadFinger = id >= 0
            if (hadFinger) {
                sink.up(id, px, py)
                id = -1
            }
            firing = true
            if (hadFinger || gap) {
                gap = true
                gapAt = clock.now()
                clock.post(FIRE_SWITCH_MS, regrabTask)
            } else {
                grab()
            }
        } else {
            if (!firing) return
            cancelIdle()
            clock.cancel(regrabTask)
            pendX = 0f; pendY = 0f
            if (id >= 0) { sink.up(id, px, py); id = -1 }
            firing = false
            gap = false
        }
    }

    fun onDelta(dx: Float, dy: Float) {
        if (!active) return
        val sx = dx * sensX
        val sy = dy * sensY
        if (sx == 0f && sy == 0f) return
        if (gap) {
            pendX += sx; pendY += sy
            capPending()
            if (clock.now() - gapAt > GAP_MAX_MS) regrab()
            return
        }
        if (id < 0 && !grab()) return
        applyMove(sx, sy)
        lastDeltaAt = clock.now()
        scheduleIdle()
    }

    private fun scheduleIdle() {
        if (idlePosted || firing) return
        idlePosted = true
        clock.post(IDLE_MS, idleTask)
    }

    private fun idleCheck() {
        idlePosted = false
        if (!active || firing || gap || id < 0) return
        val left = IDLE_MS - (clock.now() - lastDeltaAt)
        if (left > 0L) {
            idlePosted = true
            clock.post(left, idleTask)
            return
        }
        val d = hypot(px - ax(), py - ay())
        if (d >= reach() * IDLE_MIN_FRAC) recenter()
    }

    private fun grab(): Boolean {
        val newId = nextId
        val x = clampScreenX(ax())
        val y = clampScreenY(ay())
        if (!sink.down(newId, x, y)) return false
        nextId = if (newId == ID_A) ID_B else ID_A
        id = newId
        px = x; py = y
        return true
    }

    // Batas kiri area kamera dikunci di 52% lebar layar agar tidak masuk area analog kiri FF
    private fun rightHalfMinX(): Float = if (screenW > 0) screenW * 0.52f else margin

    private fun clampScreenX(x: Float): Float {
        if (screenW <= 0) return x
        val lo = min(x, rightHalfMinX())
        return x.coerceIn(lo, max(lo, screenW - margin))
    }

    private fun clampScreenY(y: Float): Float {
        if (screenH <= 0) return y
        return y.coerceIn(margin, max(margin, screenH - margin))
    }

    private fun applyMove(sx: Float, sy: Float) {
        val a = clampScreenX(ax())
        val b = clampScreenY(ay())
        val nx = px + sx
        val ny = py + sy

        val minX = if (screenW > 0) min(rightHalfMinX(), a) else -1e9f
        val maxX = if (screenW > 0) max(screenW - margin, a) else 1e9f
        val minY = if (screenH > 0) min(margin, b) else -1e9f
        val maxY = if (screenH > 0) max(screenH - margin, b) else 1e9f

        var tx = nx.coerceIn(minX, maxX)
        var ty = ny.coerceIn(minY, maxY)

        val hitEdgeX = (nx < minX && px <= minX + 1f) || (nx > maxX && px >= maxX - 1f)
        val hitEdgeY = (ny < minY && py <= minY + 1f) || (ny > maxY && py >= maxY - 1f)

        val r = reach()
        val d = hypot(tx - a, ty - b)
        val hitRadius = d > r
        if (hitRadius) {
            val k = r / d
            tx = a + (tx - a) * k
            ty = b + (ty - b) * k
        }

        if (tx != px || ty != py) {
            sink.move(id, tx, ty)
            px = tx
            py = ty
        }

        if (hitRadius || ((hitEdgeX || hitEdgeY) && hypot(px - a, py - b) > 24f)) {
            if (!hitEdgeX) pendX += nx - tx
            if (!hitEdgeY) pendY += ny - ty
            capPending()
            recenter()
        }
    }

    private fun capPending() {
        val c = reach() * 1.2f
        pendX = pendX.coerceIn(-c, c)
        pendY = pendY.coerceIn(-c, c)
    }

    private fun recenter() {
        if (id >= 0) { sink.up(id, px, py); id = -1 }
        gap = true
        gapAt = clock.now()
        clock.cancel(regrabTask)
        clock.post(GAP_MS, regrabTask)
    }

    private fun regrab() {
        clock.cancel(regrabTask)
        if (!gap) return
        gap = false
        if (!active) { pendX = 0f; pendY = 0f; return }
        if (!grab()) { pendX = 0f; pendY = 0f; return }
        val dx = pendX
        val dy = pendY
        pendX = 0f; pendY = 0f
        if (dx != 0f || dy != 0f) applyMove(dx, dy)
    }
}

