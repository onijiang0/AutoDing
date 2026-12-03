package com.hello.kitty.actions

internal data class UiBox(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
    val isValid: Boolean get() = width > 0 && height > 0
}

internal data class UiNodeSnapshot(
    val text: String,
    val desc: String,
    val viewId: String,
    val bounds: UiBox,
    val clickable: Boolean,
    val inWebContainer: Boolean,
    val className: String = ""
) {
    val label: String get() = text.ifEmpty { desc }
}

internal sealed class AttendanceDecision {
    data class TapPoint(val x: Int, val y: Int, val label: String) : AttendanceDecision()
    data class ClickNav(val label: String, val node: UiNodeSnapshot) : AttendanceDecision()
    data class ScrollDown(val reason: String) : AttendanceDecision()
    data class NavigateBack(val reason: String) : AttendanceDecision()
    data class Wait(val reason: String) : AttendanceDecision()
    data class Done(val succeeded: Boolean, val reason: String) : AttendanceDecision()
}

/**
 * State machine for DingTalk's H5/Ariver attendance page (TheOneActivityMainTask / UCWebView).
 * Guarantees at most one punch tap per scheduled run, avoids false clicks on bottom tabs or out-of-range states,
 * and supports cold-start recovery (skip splash ad, scroll Workbench, navigate back from unrelated subpages).
 */
internal class AttendanceClickFlow(private val targetPunch: String?) {
    private val visitedNav = mutableSetOf<String>()
    private var initialPunchedCount: Int? = null
    private var priorSuccessLabels = emptySet<String>()
    private var pageArrivedAtMs: Long? = null
    private var clickedEntry = false
    private var stuckNavSinceMs: Long? = null
    private var scrollAttempts = 0
    private var backAttempts = 0
    private var submitted = false
    private var submittedSeenAtMs: Long? = null

    fun hasClickedEntry(): Boolean = clickedEntry

    fun didSubmit(): Boolean = submitted

    fun markSubmitted() {
        submitted = true
        submittedSeenAtMs = null
    }

    fun markNavClicked(label: String) {
        clickedEntry = label == "打卡" || label == "考勤打卡"
        pageArrivedAtMs = null
        visitedNav.add(label)
        stuckNavSinceMs = null
    }

    fun markScrolled() {
        scrollAttempts++
        stuckNavSinceMs = null
    }

    fun markBacked() {
        clickedEntry = false
        pageArrivedAtMs = null
        backAttempts++
        visitedNav.clear()
        stuckNavSinceMs = null
    }

    fun decide(
        nodes: List<UiNodeSnapshot>,
        webBounds: UiBox?,
        isLoading: Boolean,
        nowMs: Long
    ): AttendanceDecision {
        if (nodes.any(::isVerificationNode)) {
            return AttendanceDecision.Done(false, "请本人完成身份验证")
        }
        val webTextNodes = if (webBounds != null) {
            nodes.filter { it.inWebContainer && it.label.isNotBlank() }
        } else {
            emptyList()
        }
        val pageNodes = webTextNodes.ifEmpty { nodes }
        val hasAttendanceTitle = nodes.any { !it.inWebContainer &&
            it.viewId.substringAfter(":id/") in H5_TITLE_IDS && it.label == "考勤打卡" }
        val onAttendancePage = isAttendancePage(pageNodes) || (hasAttendanceTitle && webBounds != null)
        val punchedCount = parsePunchedCount(pageNodes)

        if (submitted) {
            if (onAttendancePage) {
                val baseline = initialPunchedCount
                val countIncreased = baseline != null && punchedCount != null && punchedCount > baseline
                val freshSuccess = successLabels(pageNodes, targetPunch).any { it !in priorSuccessLabels }
                if (countIncreased || freshSuccess) {
                    return AttendanceDecision.Done(true, "检测到考勤页面已打卡成功")
                }
            }
            if (submittedSeenAtMs == null) submittedSeenAtMs = nowMs
            if (nowMs - (submittedSeenAtMs ?: nowMs) < SUBMIT_RESULT_WAIT_MS) {
                return AttendanceDecision.Wait("已点击打卡，等待页面结果")
            }
            return AttendanceDecision.Done(false, "已点击打卡，未读取到新的成功结果")
        }

        if (onAttendancePage) {
            stuckNavSinceMs = null
            if (pageArrivedAtMs == null) pageArrivedAtMs = nowMs
            initialPunchedCount = punchedCount
            priorSuccessLabels = successLabels(pageNodes, targetPunch)
            if (isLoading) {
                return AttendanceDecision.Wait("考勤页面加载中")
            }

            if (hasAnyPhrase(nodes, LOCATING_PHRASES)) {
                return AttendanceDecision.Wait("正在获取考勤定位")
            }
            if (hasAnyPhrase(nodes, OUT_OF_RANGE_PHRASES)) {
                return AttendanceDecision.Wait("当前不在考勤范围，等待定位刷新")
            }

            val container = webBounds ?: estimateScreenBounds(nodes)
            val button = findPunchButton(if (webBounds == null) pageNodes else webTextNodes, targetPunch, container)
            if (button != null) {
                val inRangeConfirmed = hasInRangePhrase(pageNodes)
                val settledMs = nowMs - (pageArrivedAtMs ?: nowMs)
                if (!inRangeConfirmed && settledMs < RANGE_WAIT_MS) {
                    return AttendanceDecision.Wait("等待确认进入考勤范围")
                }
                return AttendanceDecision.TapPoint(
                    x = button.bounds.centerX,
                    y = button.bounds.centerY,
                    label = button.matchedLabel
                )
            }

            val hasReadableWebText = webBounds != null && webTextNodes.isNotEmpty()
            if (clickedEntry && hasAttendanceTitle && webBounds != null && webBounds.isValid && !hasReadableWebText) {
                val settledMs = nowMs - (pageArrivedAtMs ?: nowMs)
                if (settledMs >= OPAQUE_WEBVIEW_WAIT_MS) {
                    val tapX = webBounds.centerX
                    val tapY = webBounds.top + (webBounds.height * PUNCH_BUTTON_Y_RATIO).toInt()
                    // The punch circle is drawn inside the opaque WebView, so no native node can confirm it.
                    // Reaching here already required clicking the entry, the 考勤打卡 title and no verification UI.
                    val punchControl = findPunchButton(nodes.filter { !it.inWebContainer && it.clickable }, targetPunch, webBounds)
                    if (punchControl != null && tapX in punchControl.bounds.left until punchControl.bounds.right &&
                        tapY in punchControl.bounds.top until punchControl.bounds.bottom) {
                        return AttendanceDecision.TapPoint(tapX, tapY, punchControl.matchedLabel)
                    }
                    return AttendanceDecision.TapPoint(tapX, tapY, "考勤页圆区")
                }
                return AttendanceDecision.Wait("考勤网页渲染中（等待定位与按钮就绪）")
            }
            return AttendanceDecision.Wait("等待打卡按钮出现")
        }

        // The mini-program attendance page shows the company name as title, so no 考勤打卡 title node exists.
        // After the 打卡 entry was tapped, an opaque H5 container is the attendance page itself.
        if (clickedEntry && webBounds != null && webBounds.isValid && webTextNodes.isEmpty()) {
            // The 7s settle clock starts when the opaque container appears, including its loading phase.
            if (pageArrivedAtMs == null) pageArrivedAtMs = nowMs
            if (isLoading) return AttendanceDecision.Wait("考勤小程序加载中")
            val settledMs = nowMs - (pageArrivedAtMs ?: nowMs)
            if (settledMs >= OPAQUE_WEBVIEW_WAIT_MS) {
                val tapX = webBounds.centerX
                val tapY = webBounds.top + (webBounds.height * PUNCH_BUTTON_Y_RATIO).toInt()
                return AttendanceDecision.TapPoint(tapX, tapY, "考勤页圆区")
            }
            return AttendanceDecision.Wait("考勤小程序加载中（等待打卡圆区就绪）")
        }

        pageArrivedAtMs = null
        if (webBounds != null) return AttendanceDecision.Wait("等待识别考勤页面")
        if (clickedEntry) return AttendanceDecision.Wait("已点击入口，等待考勤页")
        // Skip splash / interstitial ad if visible during cold start.
        val skipNode = nodes.firstOrNull { node ->
            node.bounds.isValid && (node.label == "跳过" || node.label.startsWith("跳过 "))
        }
        if (skipNode != null && "跳过" !in visitedNav) {
            return AttendanceDecision.ClickNav("跳过", skipNode)
        }

        // Not on attendance page yet: navigate from DingTalk home/workbench.
        for (navLabel in NAV_PRIORITY) {
            if (navLabel in visitedNav) continue
            val candidate = findNavNode(nodes, navLabel)
            if (navLabel in listOf("打卡", "考勤打卡") && candidate != null &&
                !candidate.viewId.contains("home_bottom_tab") &&
                nodes.none { it.viewId.contains("home_bottom_tab") } && "工作台" !in visitedNav) continue
            if (candidate != null) {
                return AttendanceDecision.ClickNav(navLabel, candidate)
            }
        }

        // Recovery: if Workbench was opened but "考勤打卡" is below the fold, scroll down (up to 2 times).
        if (stuckNavSinceMs == null) stuckNavSinceMs = nowMs
        val stuckMs = nowMs - (stuckNavSinceMs ?: nowMs)
        if ("工作台" in visitedNav && scrollAttempts < MAX_SCROLL_ATTEMPTS && stuckMs >= NAV_RECOVERY_WAIT_MS) {
            return AttendanceDecision.ScrollDown("工作台首屏未找到考勤打卡，向下滑动查找")
        }

        // Recovery: if DingTalk opened into an unrelated subpage (e.g. a chat window), navigate back (up to 2 times).
        if (backAttempts < MAX_BACK_ATTEMPTS && stuckMs >= NAV_RECOVERY_WAIT_MS) {
            return AttendanceDecision.NavigateBack("当前不在钉钉首页或考勤页，尝试返回上一页")
        }

        return AttendanceDecision.Wait("等待钉钉首页或考勤入口加载")
    }

    internal data class MatchedButton(val matchedLabel: String, val bounds: UiBox)

    companion object {
        private val H5_TITLE_IDS = setOf("h5_tv_title", "h5_title_text")
        private val VERIFICATION_MARKERS = listOf("人脸", "刷脸", "活体", "识别面部", "验证", "面容", "指纹", "密码", "faceverify", "face_verify", "facerecog", "face_recog", "faceid", "faceauth", "face scan", "verify your identity", "keyguard", "fingerprint", "biometric", "liveness")
        private const val RANGE_WAIT_MS = 3_000L
        private const val OPAQUE_WEBVIEW_WAIT_MS = 7_000L
        private const val NAV_RECOVERY_WAIT_MS = 2_800L
        private const val MAX_SCROLL_ATTEMPTS = 2
        private const val MAX_BACK_ATTEMPTS = 2
        private const val PUNCH_BUTTON_Y_RATIO = 0.60f
        private const val SUBMIT_RESULT_WAIT_MS = 8_000L

        private fun isVerificationNode(node: UiNodeSnapshot): Boolean =
            listOf(node.text, node.desc, node.viewId, node.className).any { field ->
                VERIFICATION_MARKERS.any { field.contains(it, ignoreCase = true) }
            }

        private val NAV_PRIORITY = listOf("考勤打卡", "打卡", "工作台", "消息")
        private val LOCATING_PHRASES = listOf("正在定位", "定位中", "获取定位")
        private val OUT_OF_RANGE_PHRASES = listOf("不在考勤范围", "未进入考勤范围", "外勤打卡")
        private val PUNCHED_COUNT_REGEX = Regex("已打卡\\s*(\\d+)\\s*/\\s*(\\d+)")
        private val EXCLUDED_BUTTON_WORDS = listOf("成功", "外勤", "更新", "补卡", "早退", "迟到", "缺卡", "未打卡", "已打卡")

        internal fun isAttendancePage(nodes: List<UiNodeSnapshot>): Boolean {
            val labels = nodes.map { it.label }
            if (labels.any { it.contains("已进入考勤范围") || it.contains("不在考勤范围") || it.contains("查看规则") }) {
                return true
            }
            if (labels.any { PUNCHED_COUNT_REGEX.containsMatchIn(it) }) {
                return true
            }
            val hasBottomTabs = labels.any { it == "打卡" } &&
                labels.any { it == "统计" } &&
                labels.any { it == "设置" }
            if (hasBottomTabs) return true
            return labels.any { isPunchLabel(it, "上班打卡") || isPunchLabel(it, "下班打卡") }
        }

        internal fun parsePunchedCount(nodes: List<UiNodeSnapshot>): Int? {
            for (node in nodes) {
                val match = PUNCHED_COUNT_REGEX.find(node.label)
                if (match != null) {
                    return match.groupValues[1].toIntOrNull()
                }
            }
            return null
        }

        private fun successLabels(nodes: List<UiNodeSnapshot>, targetPunch: String?): Set<String> {
            val allowed = setOf("打卡成功", "极速打卡成功") + when (targetPunch) {
                null -> setOf("上班打卡成功", "下班打卡成功")
                else -> setOf("${targetPunch}成功")
            }
            return nodes.flatMap { it.label.lineSequence().map(String::trim).toList() }
                .filterTo(mutableSetOf()) { it in allowed }
        }

        internal fun findPunchButton(
            nodes: List<UiNodeSnapshot>,
            targetPunch: String?,
            container: UiBox?
        ): MatchedButton? {
            val targets = if (targetPunch != null) listOf(targetPunch) else listOf("上班打卡", "下班打卡")
            val candidates = mutableListOf<Pair<MatchedButton, Int>>()
            for (node in nodes) {
                if (!node.bounds.isValid) continue
                val matched = targets.firstOrNull { isPunchLabel(node.label, it) } ?: continue
                if (container != null && container.isValid) {
                    val bottomCutoff = container.bottom - (container.height * 0.12f).toInt()
                    if (node.bounds.centerY >= bottomCutoff) continue
                    val topCutoff = container.top + (container.height * 0.22f).toInt()
                    if (node.bounds.centerY <= topCutoff) continue
                }
                val score = scorePunchCandidate(node, container)
                candidates.add(MatchedButton(matched, node.bounds) to score)
            }
            return candidates.minByOrNull { it.second }?.first
        }

        private fun scorePunchCandidate(node: UiNodeSnapshot, container: UiBox?): Int {
            if (container == null || !container.isValid) return 0
            val idealX = container.centerX
            val idealY = container.top + (container.height * PUNCH_BUTTON_Y_RATIO).toInt()
            val dx = kotlin.math.abs(node.bounds.centerX - idealX)
            val dy = kotlin.math.abs(node.bounds.centerY - idealY)
            return dx * 2 + dy
        }

        private fun isPunchLabel(raw: String, target: String): Boolean {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return false
            if (EXCLUDED_BUTTON_WORDS.any { trimmed.contains(it) }) return false
            if (trimmed == target) return true
            if (trimmed.startsWith(target)) {
                val rest = trimmed.substring(target.length)
                if (rest.firstOrNull()?.let { it.isWhitespace() || it.isDigit() } == true) {
                    return true
                }
            }
            return false
        }

        private fun hasInRangePhrase(nodes: List<UiNodeSnapshot>): Boolean =
            nodes.any { node ->
                val text = node.label
                text.contains("已进入考勤范围") || (text.contains("已进入") && text.contains("范围"))
            }

        private fun hasAnyPhrase(nodes: List<UiNodeSnapshot>, phrases: List<String>): Boolean =
            nodes.any { node -> phrases.any { phrase -> node.label.contains(phrase) } }

        private fun findNavNode(nodes: List<UiNodeSnapshot>, label: String): UiNodeSnapshot? {
            val matches = nodes.filter { it.bounds.isValid && it.label.trim() == label }
            if (matches.isEmpty()) return null
            if (matches.size == 1) return matches.single()
            // DingTalk v9 renders twin overlapping TextViews (home_bottom_tab_text + home_bottom_tab_text_highlight).
            val distinctButtons = mutableListOf<UiNodeSnapshot>()
            for (node in matches) {
                val overlaps = distinctButtons.any { existing ->
                    kotlin.math.abs(existing.bounds.centerX - node.bounds.centerX) <= 48 &&
                        kotlin.math.abs(existing.bounds.centerY - node.bounds.centerY) <= 48
                }
                if (!overlaps) distinctButtons.add(node)
            }
            if (distinctButtons.size == 1) return distinctButtons.single()
            return distinctButtons.firstOrNull { it.viewId.contains("home_bottom_tab") }
                ?: distinctButtons.firstOrNull { it.clickable }
                ?: distinctButtons.maxByOrNull { it.bounds.centerY }
        }

        private fun estimateScreenBounds(nodes: List<UiNodeSnapshot>): UiBox? {
            val valid = nodes.filter { it.bounds.isValid }
            if (valid.isEmpty()) return null
            return UiBox(
                left = valid.minOf { it.bounds.left },
                top = valid.minOf { it.bounds.top },
                right = valid.maxOf { it.bounds.right },
                bottom = valid.maxOf { it.bounds.bottom }
            )
        }
    }
}
