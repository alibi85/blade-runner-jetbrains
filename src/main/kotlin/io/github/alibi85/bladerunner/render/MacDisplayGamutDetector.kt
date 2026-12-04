package io.github.alibi85.bladerunner.render

import com.intellij.ui.mac.foundation.Foundation
import com.intellij.ui.mac.foundation.ID
import java.awt.GraphicsConfiguration

/**
 * Per-monitor macOS wide-gamut (Display P3) detector backed by AppKit's
 * `[NSScreen canRepresentDisplayGamut:NSDisplayGamutP3]`.
 *
 * OpenJDK / JBR on macOS identifies each screen's [java.awt.GraphicsDevice] via
 * `"Display <CGDirectDisplayID>"`, matching `NSScreen.deviceDescription[@"NSScreenNumber"]`.
 * Checking the display gamut per monitor ensures P3 compensation is active only on
 * wide-gamut screens (e.g. MacBook Pro Retina, Studio Display, Pro Display XDR) and
 * automatically turns off when a window moves to an external sRGB monitor.
 */
object MacDisplayGamutDetector {

    /** Apple AppKit `NSDisplayGamutP3 = 2` (`NSDisplayGamutSRGB = 1`). */
    internal const val NS_DISPLAY_GAMUT_P3: Long = 2L

    internal const val DEFAULT_TTL_NANOS: Long = 2_000_000_000L

    private const val DISPLAY_ID_PREFIX = "Display "

    internal val defaultCache: DisplayGamutCache = DisplayGamutCache(
        probe = ::queryMacDisplays,
    )

    /**
     * Parses OpenJDK macOS `CGraphicsDevice.getIDstring()` (`"Display <uint32>"`).
     * Returns `null` for offscreen buffers (`"BufferedImage"`), Linux/Windows IDs, or malformed values.
     */
    fun parseMacDisplayId(idString: String?): Long? {
        if (idString == null || !idString.startsWith(DISPLAY_ID_PREFIX)) return null
        val suffix = idString.substring(DISPLAY_ID_PREFIX.length)
        if (suffix.isEmpty()) return null
        val parsed = suffix.toLongOrNull() ?: return null
        return if (parsed >= 0L) parsed else null
    }

    /**
     * Returns `true` iff the monitor backing [graphicsConfig] (or [componentConfig] when
     * [graphicsConfig] is an offscreen Swing backbuffer) supports Display P3 on macOS.
     */
    fun isWideGamut(
        graphicsConfig: GraphicsConfiguration?,
        componentConfig: GraphicsConfiguration? = null,
    ): Boolean {
        if (!DisplayP3ColorMapper.isSupportedPlatform) return false
        return defaultCache.isWideGamut(graphicsConfig, componentConfig)
    }

    /** Clears the cached screen gamut map (e.g. on app activation or settings refresh). */
    fun invalidateCache() {
        defaultCache.invalidate()
    }

    /**
     * Queries AppKit `[NSScreen screens]` for every connected display's
     * `CGDirectDisplayID -> canRepresentDisplayGamut(NSDisplayGamutP3)` mapping.
     * Fails safely to an empty map if AppKit / Foundation is unavailable.
     */
    internal fun queryMacDisplays(): Map<Long, Boolean> {
        if (!DisplayP3ColorMapper.isSupportedPlatform) return emptyMap()
        val pool = try {
            Foundation.invoke("NSAutoreleasePool", "new")
        } catch (_: Throwable) {
            return emptyMap()
        }
        try {
            val screens = Foundation.invoke("NSScreen", "screens")
            if (screens == ID.NIL) return emptyMap()
            val count = Foundation.invoke(screens, "count").toInt()
            if (count <= 0) return emptyMap()

            val screenNumberKey = Foundation.nsString("NSScreenNumber")
            val result = HashMap<Long, Boolean>(count * 2)
            for (i in 0 until count) {
                val screen = Foundation.invoke(screens, "objectAtIndex:", i)
                if (screen == ID.NIL) continue
                val desc = Foundation.invoke(screen, "deviceDescription")
                if (desc == ID.NIL) continue
                val numObj = Foundation.invoke(desc, "objectForKey:", screenNumberKey)
                if (numObj == ID.NIL) continue
                val displayId = Foundation.invoke(numObj, "unsignedIntValue").toLong() and 0xFFFFFFFFL
                val supportsP3 = Foundation.invoke(
                    screen,
                    "canRepresentDisplayGamut:",
                    NS_DISPLAY_GAMUT_P3,
                ).booleanValue()
                result[displayId] = supportsP3
            }
            return result
        } catch (_: Throwable) {
            return emptyMap()
        } finally {
            try {
                if (pool != ID.NIL) Foundation.invoke(pool, "drain")
            } catch (_: Throwable) {
                // Ignore drain failures during shutdown
            }
        }
    }
}

/**
 * Thread-safe, TTL-bounded cache for `CGDirectDisplayID -> isDisplayP3` lookups.
 * Factored out so unit tests can inject deterministic probes and synthetic clocks.
 */
internal class DisplayGamutCache(
    private val probe: () -> Map<Long, Boolean>,
    private val clockNanos: () -> Long = System::nanoTime,
    private val ttlNanos: Long = MacDisplayGamutDetector.DEFAULT_TTL_NANOS,
) {
    private data class Snapshot(
        val displays: Map<Long, Boolean>,
        val expiresAtNanos: Long,
    )

    @Volatile
    private var snapshot: Snapshot? = null

    private val lock = Any()

    fun isWideGamut(
        graphicsConfig: GraphicsConfiguration?,
        componentConfig: GraphicsConfiguration? = null,
    ): Boolean {
        val displayId = resolveDisplayId(graphicsConfig, componentConfig) ?: return false
        return currentDisplays()[displayId] == true
    }

    fun isWideGamut(displayId: Long): Boolean = currentDisplays()[displayId] == true

    fun invalidate() {
        snapshot = null
    }

    private fun resolveDisplayId(
        graphicsConfig: GraphicsConfiguration?,
        componentConfig: GraphicsConfiguration?,
    ): Long? {
        MacDisplayGamutDetector.parseMacDisplayId(graphicsConfig?.device?.getIDstring())?.let { return it }
        return MacDisplayGamutDetector.parseMacDisplayId(componentConfig?.device?.getIDstring())
    }

    private fun currentDisplays(): Map<Long, Boolean> {
        val now = clockNanos()
        val cached = snapshot
        if (cached != null && now < cached.expiresAtNanos) {
            return cached.displays
        }
        return synchronized(lock) {
            val recheck = snapshot
            val currentNow = clockNanos()
            if (recheck != null && currentNow < recheck.expiresAtNanos) {
                recheck.displays
            } else {
                val fresh = try {
                    probe()
                } catch (_: Throwable) {
                    emptyMap()
                }
                snapshot = Snapshot(fresh, currentNow + ttlNanos)
                fresh
            }
        }
    }
}
