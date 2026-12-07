package io.github.alibi85.bladerunner.render

import io.github.alibi85.bladerunner.settings.BladeRunnerSettings
import io.github.alibi85.bladerunner.ui.BladeRunnerGlowGraphics2D
import io.github.alibi85.bladerunner.ui.GlowTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.awt.Color
import java.awt.Font
import java.awt.GraphicsEnvironment
import java.awt.Rectangle
import java.awt.Window
import java.awt.image.BufferedImage
import javax.swing.JLayeredPane
import javax.swing.JPanel
import javax.swing.JRootPane
import javax.swing.JScrollBar
import javax.swing.JScrollPane

class MacEditorP3LayerManagerTest {

    private fun assertExactPartition(
        w: Int,
        h: Int,
        cutouts: List<Rectangle>,
        exclusions: List<Rectangle>,
        mask: List<Rectangle>,
    ) {
        // 1. All returned rects must have positive area and stay within [0, w) x [0, h).
        for (r in mask) {
            assertTrue("non-positive rect: $r", r.width > 0 && r.height > 0)
            assertTrue("rect out of bounds: $r in ${w}x$h", r.x >= 0 && r.y >= 0 && r.x + r.width <= w && r.y + r.height <= h)
        }
        // 2. Pairwise disjoint (prevents double-applying CoreImage backgroundFilters).
        for (i in mask.indices) {
            for (j in i + 1 until mask.size) {
                val inter = mask[i].intersection(mask[j])
                assertTrue(
                    "overlapping mask rects: ${mask[i]} and ${mask[j]}",
                    inter.width <= 0 || inter.height <= 0,
                )
            }
        }
        // 3. Exact pixel coverage matches: masked iff (!inCutout || inExclusion).
        for (y in 0 until h) {
            for (x in 0 until w) {
                val inCutout = cutouts.any { it.contains(x, y) }
                val inExclusion = exclusions.any { it.contains(x, y) }
                val expectMasked = !inCutout || inExclusion
                val actualMasked = mask.any { it.contains(x, y) }
                assertEquals("pixel ($x,$y) mismatch", expectMasked, actualMasked)
            }
        }
    }

    @Test
    fun singleCenteredEditorProducesFourDisjointStrips() {
        val cutouts = listOf(Rectangle(10, 8, 30, 20))
        val mask = MacEditorP3LayerManager.computeMaskRects(60, 40, cutouts, emptyList())
        assertEquals(4, mask.size)
        assertExactPartition(60, 40, cutouts, emptyList(), mask)
    }

    @Test
    fun splitEditorsAndOverlappingPopupsPartitionExactly() {
        val cutouts = listOf(
            Rectangle(12, 6, 20, 28), // left split
            Rectangle(34, 6, 20, 28), // right split (2px divider at x=32..33)
        )
        val exclusions = listOf(
            Rectangle(16, 12, 8, 10), // autocomplete wholly inside left split
            Rectangle(28, 18, 12, 6), // tooltip straddling divider into both splits
            Rectangle(4, 2, 12, 8),   // dropdown overlapping left edge of left split
        )
        val mask = MacEditorP3LayerManager.computeMaskRects(60, 40, cutouts, exclusions)
        assertExactPartition(60, 40, cutouts, exclusions, mask)
    }

    @Test
    fun fullWindowEditorProducesEmptyMask() {
        val mask = MacEditorP3LayerManager.computeMaskRects(
            80,
            50,
            listOf(Rectangle(-5, -5, 100, 70)),
            emptyList(),
        )
        assertTrue("expected empty mask, got $mask", mask.isEmpty())
    }

    @Test
    fun emptyOrOutOfBoundsEditorsMaskWholeWindow() {
        assertEquals(
            listOf(Rectangle(40, 30)),
            MacEditorP3LayerManager.computeMaskRects(40, 30, emptyList(), emptyList()),
        )
        assertEquals(
            listOf(Rectangle(40, 30)),
            MacEditorP3LayerManager.computeMaskRects(40, 30, listOf(Rectangle(50, 50, 10, 10)), emptyList()),
        )
        assertTrue(MacEditorP3LayerManager.computeMaskRects(0, 30, emptyList(), emptyList()).isEmpty())
    }

    @Test
    fun intMaxValueOverflowDoesNotDropCutoutsOrExclusions() {
        // Unbounded cutout starting at (10, 5) with Int.MAX_VALUE dimensions must clamp to window bounds.
        val cutoutMask = MacEditorP3LayerManager.computeMaskRects(
            40,
            30,
            listOf(Rectangle(10, 5, Int.MAX_VALUE, Int.MAX_VALUE)),
            emptyList(),
        )
        assertExactPartition(
            40,
            30,
            listOf(Rectangle(10, 5, 30, 25)),
            emptyList(),
            cutoutMask,
        )

        // Unbounded exclusion starting at (20, 15) must re-mask the lower-right quadrant.
        val exclMask = MacEditorP3LayerManager.computeMaskRects(
            40,
            30,
            listOf(Rectangle(0, 0, Int.MAX_VALUE, Int.MAX_VALUE)),
            listOf(Rectangle(20, 15, Int.MAX_VALUE, Int.MAX_VALUE)),
        )
        assertEquals(listOf(Rectangle(20, 15, 20, 15)), exclMask)

        // Int.MIN_VALUE sizes are treated as empty and skipped without overflow.
        val negSizeMask = MacEditorP3LayerManager.computeMaskRects(
            40,
            30,
            listOf(Rectangle(10, 10, Int.MIN_VALUE, 10)),
            emptyList(),
        )
        assertEquals(listOf(Rectangle(0, 0, 40, 30)), negSizeMask)
    }

    @Test
    fun overlappingCutoutsAndNonPositiveRectanglesPartitionExactly() {
        val cutouts = listOf(
            Rectangle(5, 5, 20, 20),
            Rectangle(15, 10, 20, 18),  // overlaps first cutout
            Rectangle(10, 10, 0, 15),   // zero width
            Rectangle(10, 10, 15, 0),   // zero height
            Rectangle(10, 10, -8, -4),  // negative dimensions
        )
        val exclusions = listOf(
            Rectangle(18, 14, 6, 6),
            Rectangle(18, 14, 0, 6),
            Rectangle(18, 14, -3, 6),
        )
        val mask = MacEditorP3LayerManager.computeMaskRects(50, 40, cutouts, exclusions)
        val validCutouts = cutouts.filter { it.width > 0 && it.height > 0 }
        val validExclusions = exclusions.filter { it.width > 0 && it.height > 0 }
        assertExactPartition(50, 40, validCutouts, validExclusions, mask)
    }

    @Test
    fun nativeP3GraphicsSkipsSoftwareCompensationAndMatchesGutterAndDiffBackgrounds() {
        assumeTrue("DisplayP3ColorMapper only activates on macOS", DisplayP3ColorMapper.isSupportedPlatform)

        val atlas = GlyphGlowAtlas()
        val settings = BladeRunnerSettings.State(enabled = false, nativeP3 = true)

        fun renderSample(
            isNativeP3: Boolean,
            drawFill: Color,
            target: GlowTarget = GlowTarget.EDITOR,
        ): Pair<Int, Int> {
            val img = BufferedImage(40, 40, BufferedImage.TYPE_INT_ARGB)
            val raw = img.createGraphics()
            val g = BladeRunnerGlowGraphics2D(
                graphics = raw,
                atlas = atlas,
                settings = { settings },
                isActive = { false },
                target = target,
                isSchemeActive = { true },
                isWideGamut = { _, _ -> true },
                isNativeP3 = isNativeP3,
            )
            g.color = drawFill
            g.fillRect(0, 0, 40, 40)
            g.font = Font(Font.MONOSPACED, Font.BOLD, 28)
            g.color = Color(0xFF, 0x83, 0xA8) // canonical Blade Runner Pink #FF83A8
            g.drawString("█", 4, 30)
            g.dispose()

            val bgPixel = img.getRGB(39, 39) and 0xFFFFFF
            var bestTextPixel = 0
            var maxRed = -1
            for (y in 0 until 40) {
                for (x in 0 until 40) {
                    val rgb = img.getRGB(x, y) and 0xFFFFFF
                    val r = (rgb ushr 16) and 0xFF
                    if (rgb != bgPixel && r > maxRed) {
                        maxRed = r
                        bestTextPixel = rgb
                    }
                }
            }
            return bgPixel to bestTextPixel
        }

        // Native P3 editor: #FF83A8 passes straight through uncompensated; all 8 full-line gutter/diff backgrounds match.
        val expectedRemaps = listOf(
            0x141A28 to 0x151A27, // editor background
            0x1B2335 to 0x1D2334, // caret row
            0x16313A to 0x1D3039, // DIFF_INSERTED
            0x4B1532 to 0x451931, // DIFF_CONFLICT
            0x34172E to 0x30182D, // DIFF_DELETED / BREAKPOINT_ATTRIBUTES
            0x162238 to 0x192236, // NOT_TOP_FRAME_ATTRIBUTES
            0x101520 to 0x11151F, // READONLY_BACKGROUND
            0x302D2B to 0x2F2D2B, // DIFF_MODIFIED / EXECUTIONPOINT_ATTRIBUTES
        )
        for ((srcRgb, wantRgb) in expectedRemaps) {
            val (nativeBg, nativePink) = renderSample(isNativeP3 = true, drawFill = Color(srcRgb))
            assertEquals("native P3 editor bg for ${srcRgb.toString(16)}", wantRgb, nativeBg)
            assertEquals(0xFF83A8, nativePink)

            // GlowTarget.UI must stay completely untouched even if isNativeP3 = true.
            val (uiBg, _) = renderSample(isNativeP3 = true, drawFill = Color(srcRgb), target = GlowTarget.UI)
            assertEquals("UI target bg must not remap for ${srcRgb.toString(16)}", srcRgb, uiBg)

            // Software fallback (isNativeP3 = false) leaves background untouched.
            val (softBg, softPink) = renderSample(isNativeP3 = false, drawFill = Color(srcRgb))
            assertEquals("software fallback bg for ${srcRgb.toString(16)}", srcRgb, softBg)
            assertEquals(DisplayP3ColorMapper.compensateRgb(0xFF83A8), softPink)
        }

        // Selection #16335B does not cross the gutter seam and stays untouched.
        val (nativeSel, _) = renderSample(isNativeP3 = true, drawFill = Color(0x16, 0x33, 0x5B))
        assertEquals(0x16335B, nativeSel)

        // wrapOrRetarget must create a new wrapper when isNativeP3 toggles.
        val img = BufferedImage(8, 8, BufferedImage.TYPE_INT_ARGB)
        val raw = img.createGraphics()
        val wFalse = BladeRunnerGlowGraphics2D.wrapOrRetarget(
            graphics = raw,
            atlas = atlas,
            settings = { settings },
            isActive = { false },
            target = GlowTarget.EDITOR,
            isNativeP3 = false,
        )
        val wTrue = BladeRunnerGlowGraphics2D.wrapOrRetarget(
            graphics = wFalse,
            atlas = atlas,
            settings = { settings },
            isActive = { false },
            target = GlowTarget.EDITOR,
            isNativeP3 = true,
        )
        assertNotSame(wFalse, wTrue)
        raw.dispose()
    }

    @Test
    fun popupGlassAndNestedEditorsAreExcludedFromNativeP3() {
        val rootPane = JRootPane()

        // Regular main editor inside contentPane -> NOT excluded.
        val mainEditor = JPanel()
        rootPane.contentPane.add(mainEditor)
        assertFalse(MacEditorP3LayerManager.isInsideExcludedEditorContainer(mainEditor, rootPane) { it === mainEditor })

        // Nested editor (e.g. ComponentInlay) inside mainEditor -> excluded.
        val inlayWrapper = JPanel()
        val nestedEditor = JPanel()
        inlayWrapper.add(nestedEditor)
        mainEditor.add(inlayWrapper)
        assertTrue(MacEditorP3LayerManager.isInsideExcludedEditorContainer(nestedEditor, rootPane) { it === mainEditor })

        // Editor inside lightweight popup at PALETTE_LAYER / POPUP_LAYER -> excluded.
        val popupContainer = JPanel()
        val popupEditor = JPanel()
        popupContainer.add(popupEditor)
        rootPane.layeredPane.add(popupContainer)
        rootPane.layeredPane.setLayer(popupContainer, JLayeredPane.POPUP_LAYER)
        assertTrue(MacEditorP3LayerManager.isInsideExcludedEditorContainer(popupEditor, rootPane) { false })

        // Editor inside glassPane -> excluded.
        val glass = JPanel()
        val glassEditor = JPanel()
        glass.add(glassEditor)
        rootPane.glassPane = glass
        assertTrue(MacEditorP3LayerManager.isInsideExcludedEditorContainer(glassEditor, rootPane) { false })
    }

    @Test
    fun floatingToolbarExcludedWhileScrollPaneAndTransparentCustomLayerPreserved() {
        val rootPane = JRootPane()
        rootPane.setBounds(0, 0, 200, 150)
        rootPane.contentPane.layout = null
        rootPane.contentPane.setBounds(0, 0, 200, 150)

        val editorRoot = JPanel(null).apply { setBounds(0, 0, 200, 150) }
        val editorLayered = JLayeredPane().apply { setBounds(10, 10, 180, 130) }
        val editorComp = JPanel().apply { setBounds(0, 0, 180, 130) }
        val scrollPane = JScrollPane(editorComp).apply { setBounds(0, 0, 180, 130) }
        val scrollBar = JScrollBar().apply { setBounds(168, 0, 12, 130) }
        val floatingToolbar = JPanel().apply { setBounds(120, 100, 50, 20) }
        val fullTransparentLayer = JPanel(null).apply {
            isOpaque = false
            setBounds(0, 0, 180, 130)
        }
        val customBadge = JPanel().apply { setBounds(140, 4, 30, 16) }
        fullTransparentLayer.add(customBadge)

        editorLayered.add(scrollPane)
        editorLayered.setLayer(scrollPane, JLayeredPane.DEFAULT_LAYER)
        editorLayered.add(scrollBar)
        editorLayered.setLayer(scrollBar, JLayeredPane.PALETTE_LAYER)
        editorLayered.add(floatingToolbar)
        editorLayered.setLayer(floatingToolbar, JLayeredPane.PALETTE_LAYER)
        editorLayered.add(fullTransparentLayer)
        editorLayered.setLayer(fullTransparentLayer, JLayeredPane.PALETTE_LAYER)
        editorRoot.add(editorLayered)
        rootPane.contentPane.add(editorRoot)
        rootPane.doLayout()

        val exclusions = ArrayList<Rectangle>()
        MacEditorP3LayerManager.collectEditorLayeredOverlays(
            editorRoot = editorRoot,
            editorComp = editorComp,
            editorClipped = Rectangle(10, 10, 180, 130),
            rootPane = rootPane,
            outExclusions = exclusions,
            requireShowing = false,
        )

        assertEquals(
            setOf(
                Rectangle(130, 110, 50, 20), // floatingToolbar
                Rectangle(150, 14, 30, 16),  // customBadge unwrapped from fullTransparentLayer
            ),
            exclusions.toSet(),
        )
    }

    @Test
    fun concurrentAttachTeardownGenerationTransitionsStayBalanced() {
        assumeFalse("Requires non-headless AWT Window (covered on Linux via xvfb-run)", GraphicsEnvironment.isHeadless())
        val manager = MacEditorP3LayerManager()
        val dummyWindow = Window(null)
        try {
            val state = MacEditorP3LayerManager.WindowState(dummyWindow)
            val rect1 = listOf(Rectangle(0, 0, 10, 10))
            val rect2 = listOf(Rectangle(0, 0, 20, 10))

            // 1. Initial sync queues gen 1; duplicate sync while in-flight is deduplicated (-1).
            val gen1 = manager.beginApplyLocked(state, emptySet(), 100, 80, rect1)
            assertTrue(gen1 > 0)
            assertEquals(-1L, manager.beginApplyLocked(state, emptySet(), 100, 80, rect1))

            // 2. Race A: teardown runs on EDT before AppKit completes gen 1.
            val (tdGen, wasActive) = manager.beginTeardownLocked(state)
            assertTrue(tdGen > gen1)
            assertFalse(wasActive)
            assertEquals(0, manager.activeWindowCount.get())
            // AppKit completes gen 1 -> MUST instruct caller to detach, never leak active/count.
            assertEquals(MacEditorP3LayerManager.ApplyOutcome.DETACH_NOW, manager.completeApplyLocked(state, gen1))
            assertFalse(state.active)
            assertEquals(0, manager.activeWindowCount.get())

            // 3. Race A' / smooth resize: gen 3 starts, gen 4 supersedes before gen 3 commits.
            val gen3 = manager.beginApplyLocked(state, emptySet(), 100, 80, rect1)
            val gen4 = manager.beginApplyLocked(state, emptySet(), 100, 80, rect2)
            assertTrue(gen4 > gen3)
            assertEquals(MacEditorP3LayerManager.ApplyOutcome.BECAME_ACTIVE, manager.completeApplyLocked(state, gen3))
            assertTrue(state.active)
            assertTrue(state.attachInFlight) // gen 4 still pending
            assertEquals(1, manager.activeWindowCount.get())
            assertEquals(MacEditorP3LayerManager.ApplyOutcome.STAYED_ACTIVE, manager.completeApplyLocked(state, gen4))
            assertFalse(state.attachInFlight)
            assertEquals(1, manager.activeWindowCount.get())

            // 4. Normal teardown drops active & count back to 0.
            val (_, wasActiveOnTd) = manager.beginTeardownLocked(state)
            assertTrue(wasActiveOnTd)
            assertFalse(state.active)
            assertEquals(0, manager.activeWindowCount.get())

            // 5. Missing native layer aborts cleanly and clears cached geometry so retry isn't suppressed.
            val gen5 = manager.beginApplyLocked(state, emptySet(), 100, 80, rect1)
            manager.abortApplyNoNativeLayerLocked(state, gen5)
            assertFalse(state.attachInFlight)
            val gen6 = manager.beginApplyLocked(state, emptySet(), 100, 80, rect1)
            assertTrue("retry after abort must not be deduplicated", gen6 > gen5)
            assertEquals(MacEditorP3LayerManager.ApplyOutcome.BECAME_ACTIVE, manager.completeApplyLocked(state, gen6))

            // Abort while already active also clears unapplied cached geometry so retry isn't suppressed.
            val gen7 = manager.beginApplyLocked(state, emptySet(), 120, 90, rect2)
            assertTrue(gen7 > gen6)
            manager.abortApplyNoNativeLayerLocked(state, gen7)
            assertTrue(state.active)
            assertFalse(state.attachInFlight)
            val gen8 = manager.beginApplyLocked(state, emptySet(), 120, 90, rect2)
            assertTrue("retry after active abort must not be deduplicated", gen8 > gen7)
            assertEquals(MacEditorP3LayerManager.ApplyOutcome.STAYED_ACTIVE, manager.completeApplyLocked(state, gen8))

            // 6. markFailedLocked resets activeWindowCount and blocks further applies.
            assertTrue(manager.markFailedLocked(state))
            assertFalse(state.active)
            assertTrue(state.failed)
            assertEquals(0, manager.activeWindowCount.get())
            assertEquals(-1L, manager.beginApplyLocked(state, emptySet(), 100, 80, rect2))
        } finally {
            dummyWindow.dispose()
        }
    }
}