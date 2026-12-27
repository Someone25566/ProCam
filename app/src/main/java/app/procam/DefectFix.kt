package app.procam

/**
 * Applies a defect map to a luma plane of the same photo, filling each pixel from its good
 * neighbours.
 *
 * Filling runs outward-in over several passes: a dark pixel next to a good one takes the average of
 * its good neighbours and becomes good itself, so a cluster closes from its edge instead of smearing
 * all at once. `applyRaw` is the fill on its own, so it can be tested without a map or any Android
 * class.
 */
object DefectFix {
    fun apply(y: ByteArray, w: Int, h: Int, map: DefectMap) {
        if (map.count == 0) return
        val bad = BooleanArray(w * h)
        for (i in 0 until map.count) {
            val x = (map.points[i * 2] * w).toInt()
            val yy = (map.points[i * 2 + 1] * h).toInt()
            if (x in 0 until w && yy in 0 until h) bad[yy * w + x] = true
        }
        applyRaw(y, w, h, bad)
    }

    fun applyRaw(y: ByteArray, w: Int, h: Int, bad: BooleanArray) {
        var any = false
        for (b in bad) if (b) { any = true; break }
        if (!any) return
        var remaining = 0
        for (b in bad) if (b) remaining++
        val work = y.clone()
        var pass = 0
        while (remaining > 0 && pass < 8) {
            var changed = 0
            for (yy in 1 until h - 1) {
                val o = yy * w
                for (x in 1 until w - 1) {
                    val i = o + x
                    if (!bad[i]) continue
                    var sum = 0
                    var cnt = 0
                    for (dy in -1..1) {
                        for (dx in -1..1) {
                            if (dx == 0 && dy == 0) continue
                            val j = i + dy * w + dx
                            if (bad[j]) continue
                            sum += work[j].toInt() and 255
                            cnt++
                        }
                    }
                    if (cnt >= 2) { val v = (sum / cnt).toByte(); y[i] = v; work[i] = v; bad[i] = false; changed++ }
                }
            }
            remaining -= changed
            pass++
            if (changed == 0) break
        }
    }
}
