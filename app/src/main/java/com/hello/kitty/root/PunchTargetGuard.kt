package com.hello.kitty.root

/** Fail closed before a shell tap, which otherwise targets whatever app currently has focus. */
internal object PunchTargetGuard {
    const val HOME = "com.alibaba.android.rimet.biz.LaunchHomeActivity"
    const val ATTENDANCE = "com.alibaba.lightapp.runtime.ariver.TheOneActivityMainTask"
    private const val DINGTALK_PKG = "com.alibaba.android.rimet"
    private const val PACKAGE = "$DINGTALK_PKG/"

    private data class RectBox(val l: Int, val t: Int, val r: Int, val b: Int) {
        fun contains(x: Int, y: Int): Boolean = x in l until r && y in t until b
    }

    private data class WindowEntry(
        val title: String,
        val pkg: String,
        val notTouchable: Boolean,
        val visible: Boolean,
        val onScreen: Boolean,
        val boxes: List<RectBox>
    )

    fun foreground(top: String, activity: String): Boolean {
        val component = if (activity.startsWith("com.alibaba.android.rimet.")) {
            PACKAGE + activity.removePrefix(DINGTALK_PKG)
        } else {
            PACKAGE + activity
        }
        return Regex("(?:^|\\s)" + Regex.escape(component) + "(?=[}\\s]|$)")
            .containsMatchIn(top)
    }

    fun insideScreen(x: Int, y: Int, width: Int, height: Int): Boolean =
        width > 0 && height > 0 && x > 0 && y > 0 && x < width && y < height

    fun entry(pageActivity: String, top: String, text: String, viewId: String,
              x: Int, y: Int, width: Int, height: Int): Boolean =
        pageActivity == HOME && foreground(top, HOME) && text == "打卡" &&
            viewId == "im_ding_kit_item_txt" && insideScreen(x, y, width, height)

    fun circle(pageActivity: String, top: String, text: String, punch: String?,
               x: Int, y: Int, l: Int, t: Int, r: Int, b: Int,
               width: Int, height: Int): Boolean {
        val label = when {
            text.contains("上班打卡") && !text.contains("下班打卡") -> "上班打卡"
            text.contains("下班打卡") && !text.contains("上班打卡") -> "下班打卡"
            else -> return false
        }
        return pageActivity == ATTENDANCE && foreground(top, ATTENDANCE) &&
            (punch == null || punch == label) && insideScreen(x, y, width, height) &&
            l >= 0 && t >= 0 && r <= width && b <= height &&
            r - l >= 60 && b - t >= 60 && x in l..r && y in t..b
    }

    /**
     * Checks Z-ordered windows from `dumpsys window windows` and current focus window.
     * Returns a non-null description when a heads-up notification (`NotificationShade`),
     * expanded shade, floating window, or DingTalk top `PopupWindow` sits above the target
     * activity and covers (x, y) while accepting touch input.
     */
    fun obscuredBy(windowsDump: String, currentFocus: String, targetActivity: String, x: Int, y: Int): String? {
        // Fail closed: an empty focus, an empty dump or an unparsable dump all mean "we cannot
        // prove the target is unobscured", which must not be treated as "clear".
        if (currentFocus.isBlank()) return "无法读取焦点窗口，暂不点击"
        if (!currentFocus.contains(PACKAGE)) return "焦点窗口非钉钉($currentFocus)"
        if (windowsDump.isBlank()) return "窗口列表为空，无法确认无遮挡"
        val windows = parseWindows(windowsDump)
        if (windows.isEmpty()) return "窗口列表解析失败，无法确认无遮挡"
        val shortName = targetActivity.substringAfterLast('.')
        for (win in windows) {
            if (win.pkg == DINGTALK_PKG &&
                !win.title.startsWith("PopupWindow") &&
                (win.title.contains(targetActivity) || win.title.contains(".$shortName"))
            ) {
                return null
            }
            if (!win.visible || !win.onScreen || win.notTouchable) continue
            if (win.boxes.none { it.contains(x, y) }) continue
            if (win.pkg != DINGTALK_PKG || win.title.startsWith("PopupWindow")) {
                return if (win.pkg.isNotBlank()) "${win.title}(${win.pkg})" else win.title
            }
        }
        return "目标窗口($shortName)未处于可点击层"
    }

    private fun parseWindows(dump: String): List<WindowEntry> {
        val headerRegex = Regex("""^\s*Window #\d+\s+Window\{[^}]*\s+(?:u\d+\s+)?([^}]+)\}""")
        val pkgRegex = Regex("""\bpackage=([^\s]+)""")
        val regionRectRegex = Regex("""\((-?\d+),(-?\d+),(-?\d+),(-?\d+)\)""")
        val frameRegex = Regex("""\bframe=\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]""")

        val list = mutableListOf<WindowEntry>()
        var title: String? = null
        var pkg = ""
        var notTouchable = false
        var visible = false
        var hasOnScreen = false
        var onScreen = false
        var regionBoxes = mutableListOf<RectBox>()
        var frameBox: RectBox? = null

        fun flush() {
            val t = title ?: return
            val boxes = if (regionBoxes.isNotEmpty()) regionBoxes else listOfNotNull(frameBox)
            list += WindowEntry(
                title = t,
                pkg = pkg,
                notTouchable = notTouchable,
                visible = visible,
                onScreen = if (hasOnScreen) onScreen else visible,
                boxes = boxes
            )
        }

        for (rawLine in dump.lineSequence()) {
            val line = rawLine.trim()
            val header = headerRegex.find(rawLine)
            if (header != null) {
                flush()
                title = header.groupValues[1].trim()
                pkg = ""
                notTouchable = false
                visible = false
                hasOnScreen = false
                onScreen = false
                regionBoxes = mutableListOf()
                frameBox = null
                continue
            }
            if (title == null) continue
            pkgRegex.find(line)?.let { pkg = it.groupValues[1] }
            if (line.startsWith("fl=") && line.contains("NOT_TOUCHABLE")) {
                notTouchable = true
            }
            if (line.startsWith("touchable region=")) {
                regionRectRegex.findAll(line).forEach { m ->
                    val l = m.groupValues[1].toIntOrNull() ?: return@forEach
                    val t = m.groupValues[2].toIntOrNull() ?: return@forEach
                    val r = m.groupValues[3].toIntOrNull() ?: return@forEach
                    val b = m.groupValues[4].toIntOrNull() ?: return@forEach
                    if (r > l && b > t) regionBoxes += RectBox(l, t, r, b)
                }
            }
            if (line.contains("frame=[")) {
                frameRegex.find(line)?.let { m ->
                    val l = m.groupValues[1].toIntOrNull() ?: return@let
                    val t = m.groupValues[2].toIntOrNull() ?: return@let
                    val r = m.groupValues[3].toIntOrNull() ?: return@let
                    val b = m.groupValues[4].toIntOrNull() ?: return@let
                    if (r > l && b > t) frameBox = RectBox(l, t, r, b)
                }
            }
            if (line.startsWith("isOnScreen=")) {
                hasOnScreen = true
                onScreen = line.endsWith("true")
            }
            if (line.startsWith("isVisible=")) {
                visible = line.endsWith("true")
            }
        }
        flush()
        return list
    }
}
