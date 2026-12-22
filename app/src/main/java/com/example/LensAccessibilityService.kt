package com.example

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Point
import android.os.Build
import android.view.Display
import android.graphics.Path
import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.function.BooleanSupplier

class LensAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Polled on demand
    }

    override fun onInterrupt() {}

    fun copyAllLensText(timeoutMs: Long, cancelled: BooleanSupplier?): Boolean {
        var deadline = System.currentTimeMillis() + timeoutMs
        var expanded = false
        var lastSelectTap = 0L
        var selectTaps = 0
        var stuckSince = 0L
        var boxFixes = 0

        while (System.currentTimeMillis() < deadline) {
            if (cancelled?.asBoolean == true) return false

            val roots = lensRoots()
            try {
                if (roots.isNotEmpty()) {
                    val copy = find(roots, COPY_TEXT_LABELS, COPY_EXCLUDE)
                    if (copy != null && !expanded) {
                        // Copy করার আগে পুরো পৃষ্ঠা সিলেক্ট করা
                        expanded = true
                        sleepQuietly(150)
                        expandSelection()
                        // টানাটানিতে সময় লাগে, তাই Copy-র জন্য সময় পরে থেকে গোনা হবে
                        deadline = maxOf(deadline, System.currentTimeMillis() + 6000)
                        continue
                    }
                    if (copy != null && click(copy)) {
                        sleepQuietly(60)
                        return true
                    }
                    val now = System.currentTimeMillis()
                    if (selectTaps < 12 && now - lastSelectTap > 1000) {
                        val sel = find(roots, SELECT_TEXT_LABELS, null)
                        if (sel != null && click(sel)) {
                            selectTaps++
                            lastSelectTap = now
                            stuckSince = 0L
                            sleepQuietly(100)
                            continue
                        }
                    }
                    // Copy ও Select text কোনোটাই নেই: Lens হয়তো ছোট একটি ছবির উপর box বসিয়েছে
                    if (stuckSince == 0L) stuckSince = now
                    if (boxFixes < 3 && now - stuckSince > 1100) {
                        stuckSince = now
                        if (fixRegionBox()) {
                            boxFixes++
                            deadline = maxOf(deadline, System.currentTimeMillis() + 5000)
                            continue
                        }
                    }
                }
            } finally {
                recycleAll(roots)
            }
            sleepQuietly(70)
        }
        return false
    }

    /** আগে start, পরে end handle টানা। কোনোটি ঠিক জায়গায় না দেখা গেলে তবেই আবার চেষ্টা। */
    private fun expandSelection() {
        lastHandles = null
        var startAt = dragHandle(end = false, own = null, other = null)
        val endAt = dragHandle(end = true, own = null, other = startAt)
        if (startAt == null) startAt = dragHandle(end = false, own = Point(0, 0), other = endAt)
        if (endAt == null) dragHandle(end = true, own = Point(0, 0), other = startAt)
    }

    private class Box(val x1: Int, val y1: Int, val x2: Int, val y2: Int, val w: Int, val h: Int)

    /** ধূসর করা পর্দায় উজ্জ্বল সাদা অংশটিই Lens-এর region box */
    private fun findRegionBox(bmp: Bitmap): Box? {
        val cell = 20
        val top = (bmp.height * 0.105f).toInt() / cell
        val bottom = (bmp.height * 0.685f).toInt() / cell
        val cols = bmp.width / cell
        val rows = bottom - top
        if (rows <= 0) return null
        val bright = BooleanArray(cols * rows)
        var outsideSum = 0L
        var outsideN = 0
        for (r in 0 until rows) for (c in 0 until cols) {
            var hit = 0
            var lum = 0
            for (dy in 0 until cell step 5) for (dx in 0 until cell step 5) {
                val p = bmp.getPixel(c * cell + dx, (top + r) * cell + dy)
                val l = (Color.red(p) + Color.green(p) + Color.blue(p)) / 3
                lum += l
                if (l > 190 && Math.abs(Color.blue(p) - Color.red(p)) < 6) hit++
            }
            val isBright = hit >= 4 // 16 নমুনার মধ্যে
            bright[r * cols + c] = isBright
            if (!isBright) { outsideSum += lum / 16; outsideN++ }
        }
        // পুরো পর্দা সাদা থাকলে (ধূসর করা নেই) এটি region box নয়
        if (outsideN == 0 || outsideSum / outsideN > 175) return null

        val seen = BooleanArray(bright.size)
        var best: List<Int> = emptyList()
        for (i in bright.indices) {
            if (!bright[i] || seen[i]) continue
            val stack = ArrayDeque<Int>()
            val comp = ArrayList<Int>()
            stack.add(i); seen[i] = true
            while (stack.isNotEmpty()) {
                val k = stack.removeLast()
                comp.add(k)
                val x = k % cols
                for (j in intArrayOf(if (x > 0) k - 1 else -1, if (x < cols - 1) k + 1 else -1, k - cols, k + cols)) {
                    if (j >= 0 && j < bright.size && bright[j] && !seen[j]) { seen[j] = true; stack.add(j) }
                }
            }
            if (comp.size > best.size) best = comp
        }
        if (best.size < 12) return null

        // Translate বোতামের ছায়ার মতো সরু অংশ বাদ দিতে: অন্তত ৩টি cell আছে এমন সারি ও কলাম নেওয়া
        val colCount = IntArray(cols)
        val rowCount = IntArray(rows)
        for (k in best) { colCount[k % cols]++; rowCount[k / cols]++ }
        val xs = (0 until cols).filter { colCount[it] >= 3 }
        val ys = (0 until rows).filter { rowCount[it] >= 3 }
        if (xs.isEmpty() || ys.isEmpty()) return null
        return Box(xs.first() * cell, (top + ys.first()) * cell, (xs.last() + 1) * cell, (top + ys.last() + 1) * cell, bmp.width, bmp.height)
    }

    private fun swipe(fromX: Float, fromY: Float, toX: Float, toY: Float, ms: Long): Boolean {
        val path = Path().apply { moveTo(fromX, fromY); lineTo(toX, toY) }
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, ms)).build()
        val done = CountDownLatch(1)
        val sent = dispatchGesture(g, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) = done.countDown()
            override fun onCancelled(gestureDescription: GestureDescription?) = done.countDown()
        }, null)
        if (!sent) return false
        done.await(2, TimeUnit.SECONDS)
        sleepQuietly(250)
        return true
    }

    /**
     * Lens যদি শুধু একটি ছবির চারপাশে box বসায়, তার উপরের-বামের কোণ পৃষ্ঠার উপরের-বামে এবং
     * নিচের-ডানের কোণ পৃষ্ঠার নিচের-ডানে টেনে পুরো পৃষ্ঠা box-এর ভেতরে আনে।
     */
    private fun fixRegionBox(): Boolean {
        val first = screenshot() ?: return false
        val box = findRegionBox(first)
        first.recycle()
        if (box == null) return false
        val w = box.w.toFloat()
        val h = box.h.toFloat()
        val pageTop = h * 0.115f
        val pageBottom = h * 0.675f
        // box ইতিমধ্যে প্রায় পুরো পৃষ্ঠা হলে কিছু করার দরকার নেই
        if (box.x1 < w * 0.06f && box.x2 > w * 0.94f && box.y1 < pageTop + h * 0.04f && box.y2 > pageBottom - h * 0.04f) return false

        // ১) উপরের-বাম কোণ
        swipe(box.x1 + 14f, box.y1 + 14f, 3f, pageTop, 550)

        // ২) নিচের-ডান কোণ (নতুন আকার দেখে)
        val second = screenshot() ?: return true
        val moved = findRegionBox(second) ?: box
        second.recycle()
        swipe(moved.x2 - 14f, moved.y2 - 14f, w - 3f, pageBottom, 550)
        return true
    }

    /** আগের screenshot-এর ফলাফল আবার কাজে লাগানো হয়, যাতে সময় বাঁচে */
    private var lastHandles: Scan? = null
    private var lastShotAt = 0L

    private class Scan(val handles: List<Point>, val width: Int, val height: Int)

    private fun scan(): Scan? {
        val shot = screenshot() ?: return null
        val result = Scan(findHandles(shot), shot.width, shot.height)
        shot.recycle()
        return result
    }

    /** handle টানে এবং টানার পর সেটি কোথায় আছে তা ফেরত দেয় (দেখা না গেলে null) */
    private fun dragHandle(end: Boolean, own: Point?, other: Point?): Point? {
        val before = lastHandles ?: scan() ?: return null
        val handles = before.handles
        val w = before.width
        val h = before.height

        fun near(a: Point, b: Point) = Math.hypot((a.x - b.x).toDouble(), (a.y - b.y).toDouble()) < w * 0.08

        // অন্য handle-কে ভুল করে টানলে selection ছোট হয়ে যাবে, তাই সেটি বাদ
        val candidates = handles.filter { p ->
            // একটিই handle দেখা গেলে উপরেরটিকে start, নিচেরটিকে end ধরা হয়
            (handles.size > 1 || (if (end) p.y > h * 0.5 else p.y < h * 0.5)) &&
                (other == null || !near(p, other)) &&
                (own == null || if (end) p.y > h * 0.4 else p.y < h * 0.55)
        }
        val from = (if (end) candidates.maxByOrNull { it.y } else candidates.minByOrNull { it.y }) ?: return null

        val toX = w * (if (end) 0.98f else 0.02f)
        val toY = h * (if (end) 0.685f else 0.09f)
        val path = Path().apply {
            moveTo(from.x.toFloat(), from.y.toFloat())
            lineTo(toX, toY)
        }
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 450))
            .build()
        val done = CountDownLatch(1)
        val sent = dispatchGesture(g, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) = done.countDown()
            override fun onCancelled(gestureDescription: GestureDescription?) = done.countDown()
        }, null)
        if (!sent) return null
        lastHandles = null
        done.await(2, TimeUnit.SECONDS)
        sleepQuietly(250)

        val after = scan() ?: return null
        lastHandles = after
        val landed = after.handles
            .filter { if (end) it.y > h * 0.55 else it.y < h * 0.4 }
            .minByOrNull { Math.hypot((it.x - toX).toDouble(), (it.y - toY).toDouble()) }
        return landed
    }

    private fun screenshot(): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        // Android প্রতি ~333ms-এ একটির বেশি screenshot নিতে দেয় না
        val wait = lastShotAt + 350 - System.currentTimeMillis()
        if (wait > 0) sleepQuietly(wait)
        lastShotAt = System.currentTimeMillis()
        val done = CountDownLatch(1)
        var out: Bitmap? = null
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, { it.run() }, object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    val hw = Bitmap.wrapHardwareBuffer(result.hardwareBuffer, result.colorSpace)
                    out = hw?.copy(Bitmap.Config.ARGB_8888, false)
                    hw?.recycle()
                    result.hardwareBuffer.close()
                    done.countDown()
                }
                override fun onFailure(errorCode: Int) = done.countDown()
            })
            done.await(2, TimeUnit.SECONDS)
        } catch (_: Exception) {}
        return out
    }

    /** গোল, ভরাট, গাঢ় নীল অংশগুলো (selection handle) খোঁজে */
    private fun findHandles(bmp: Bitmap): List<Point> {
        val step = 3
        val cols = bmp.width / step
        val rows = bmp.height / step
        val blue = BooleanArray(cols * rows) { i ->
            val y = (i / cols) * step
            if (y < bmp.height * 0.10 || y > bmp.height * 0.74) false else {
                val c = bmp.getPixel((i % cols) * step, y)
                Color.blue(c) > 165 && Color.blue(c) - Color.red(c) > 85 && Color.green(c) in 70..185 && Color.blue(c) - Color.green(c) > 35
            }
        }
        val found = mutableListOf<Point>()
        val stack = ArrayDeque<Int>()
        for (start in blue.indices) {
            if (!blue[start]) continue
            blue[start] = false
            stack.add(start)
            var n = 0
            var x1 = cols; var x2 = 0; var y1 = rows; var y2 = 0
            while (stack.isNotEmpty()) {
                val i = stack.removeLast()
                val x = i % cols
                val y = i / cols
                n++
                x1 = minOf(x1, x); x2 = maxOf(x2, x); y1 = minOf(y1, y); y2 = maxOf(y2, y)
                val next = intArrayOf(if (x > 0) i - 1 else -1, if (x < cols - 1) i + 1 else -1, i - cols, i + cols)
                for (j in next) if (j >= 0 && j < blue.size && blue[j]) { blue[j] = false; stack.add(j) }
            }
            val bw = x2 - x1 + 1
            val bh = y2 - y1 + 1
            val size = bw.toFloat() / cols
            if (size in 0.025f..0.075f && bh.toFloat() / bw in 0.55f..1.5f && n > bw * bh * 0.6f) {
                found.add(Point((x1 + x2) / 2 * step, (y1 + y2) / 2 * step))
            }
        }
        return found
    }

    fun readClipboardDirect(): String {
        return try {
            val cb = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager
            if (cb == null || !cb.hasPrimaryClip()) return ""
            val clip = cb.primaryClip ?: return ""
            if (clip.itemCount == 0) return ""
            clip.getItemAt(0).coerceToText(this)?.toString() ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    private fun lensRoots(): List<AccessibilityNodeInfo> {
        val out = mutableListOf<AccessibilityNodeInfo>()
        try {
            val windows = windows
            if (windows != null) {
                for (w in windows) {
                    val r = w.root ?: continue
                    if (isLensPackage(r.packageName)) out.add(r) else @Suppress("DEPRECATION") r.recycle()
                }
            }
        } catch (_: Exception) {}

        if (out.isEmpty()) {
            try {
                val r = rootInActiveWindow
                if (r != null) {
                    if (isLensPackage(r.packageName)) out.add(r) else @Suppress("DEPRECATION") r.recycle()
                }
            } catch (_: Exception) {}
        }
        return out
    }

    private fun find(
        roots: List<AccessibilityNodeInfo>,
        labels: Array<String>,
        exclude: Array<String>?
    ): AccessibilityNodeInfo? {
        val best = arrayOf<AccessibilityNodeInfo?>(null)
        val bestIdx = intArrayOf(Int.MAX_VALUE)
        for (root in roots) {
            walk(root, labels, exclude, best, bestIdx, 0)
            if (bestIdx[0] == 0) break
        }
        return best[0]
    }

    private fun walk(
        node: AccessibilityNodeInfo?,
        labels: Array<String>,
        exclude: Array<String>?,
        best: Array<AccessibilityNodeInfo?>,
        bestIdx: IntArray,
        depth: Int
    ) {
        if (node == null || depth > 40 || bestIdx[0] == 0) return
        if (node.isVisibleToUser) {
            for (i in labels.indices) {
                if (i >= bestIdx[0]) break
                if (matches(node, labels[i], exclude)) {
                    best[0] = node
                    bestIdx[0] = i
                    break
                }
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i)
            if (child != null) walk(child, labels, exclude, best, bestIdx, depth + 1)
        }
    }

    private fun click(node: AccessibilityNodeInfo): Boolean {
        var n: AccessibilityNodeInfo? = node
        for (i in 0 until 6) {
            if (n == null) break
            if (n.isClickable && n.isEnabled) {
                if (n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            }
            n = n.parent
        }
        val r = Rect()
        node.getBoundsInScreen(r)
        if (r.isEmpty) return false
        return tap(r.centerX(), r.centerY())
    }

    private fun tap(x: Int, y: Int): Boolean {
        return try {
            val p = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
            val g = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(p, 0, 60))
                .build()
            val done = CountDownLatch(1)
            val ok = booleanArrayOf(false)
            val dispatched = dispatchGesture(g, object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    ok[0] = true
                    done.countDown()
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    done.countDown()
                }
            }, null)
            if (!dispatched) return false
            done.await(2, TimeUnit.SECONDS)
            ok[0]
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        } catch (_: Exception) {
            false
        }
    }

    companion object {
        @Volatile
        private var instance: LensAccessibilityService? = null

        fun get(): LensAccessibilityService? = instance

        private val LENS_PACKAGES = arrayOf(
            "com.google.android.googlequicksearchbox",
            "com.google.ar.lens"
        )

        private val SELECT_TEXT_LABELS = arrayOf(
            "select text", "টেক্সট নির্বাচন", "টেক্সট সিলেক্ট", "লেখা নির্বাচন", "লেখা সিলেক্ট",
            "text auswählen", "seleccionar texto", "sélectionner le texte"
        )

        private val COPY_TEXT_LABELS = arrayOf(
            "copy text", "copy all", "টেক্সট কপি", "লেখা কপি", "সব কপি",
            "texto kopieren", "copiar texto", "copier le texte", "copy", "কপি"
        )

        private val COPY_EXCLUDE = arrayOf("image", "photo", "link", "url", "ছবি", "লিঙ্ক", "path")

        private fun isLensPackage(pkg: CharSequence?): Boolean {
            if (pkg == null) return false
            return LENS_PACKAGES.any { it.contentEquals(pkg) }
        }

        private fun matches(n: AccessibilityNodeInfo, label: String, exclude: Array<String>?): Boolean {
            val t = lower(n.text)
            val d = lower(n.contentDescription)
            val hit = (t.isNotEmpty() && t.contains(label)) || (d.isNotEmpty() && d.contains(label))
            if (!hit) return false
            if (t.length > 40 && d.length > 40) return false
            if (exclude != null) {
                for (x in exclude) {
                    if (t.contains(x) || d.contains(x)) return false
                }
            }
            return true
        }

        private fun lower(cs: CharSequence?): String =
            cs?.toString()?.trim()?.lowercase(Locale.ROOT) ?: ""

        private fun recycleAll(list: List<AccessibilityNodeInfo>) {
            for (n in list) {
                try {
                    @Suppress("DEPRECATION")
                    n.recycle()
                } catch (_: Exception) {}
            }
        }

        private fun sleepQuietly(ms: Long) {
            try {
                Thread.sleep(ms)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }
}
