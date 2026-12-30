package ai.muse.gadgeteverywhere

import ai.muse.gadgeteverywhere.DeskBoardStore.TaskItem

/** Views over the original board. Older versions persisted notifications as open tasks. */
internal object DeskPolicy {
    private val noticeSources = setOf("approval", "security", "vip", "announce", "notice")
    private val once = setOf(
        "duyệt", "duyệt một lần", "phê duyệt", "phê duyệt lần này", "cho phép lần này",
        "cho phép một lần", "cho phép 1 lần", "approve once", "allow once", "allow this time",
    )
    private val deny = setOf("từ chối", "không cho phép", "không đồng ý", "deny", "reject", "decline", "don't allow", "do not allow")

    fun isNotice(item: TaskItem) = item.source in noticeSources ||
        (item.source == "eddy" && item.id.startsWith("msg_"))

    private val sensitive = Regex(
        "payment|purchase|checkout|credit card|chuyển tiền|thanh toán|mua hàng|đặt hàng|pay now|" +
            "always allow|allow always|allow all|vĩnh viễn|luôn cho phép|cho phép (luôn|tất cả)|[\u202a-\u202e\u2066-\u2069]",
        RegexOption.IGNORE_CASE,
    )
    fun reviewInMuse(text: String) = sensitive.containsMatchIn(text)

    private val resolved = Regex(
        "\\b(?:(?:không|chưa)(?: còn)?\\s+(?:cần|chờ|xin)\\s+(?:(?:anh|bạn) )?(?:phê duyệt|duyệt|xác nhận|cho phép)|" +
            "đã (?:được )?(?:phê duyệt|duyệt|từ chối)|no (?:approval|permission) (?:is )?(?:needed|required)|" +
            "already (?:approved|denied)|approval (?:granted|withdrawn|expired))\\b",
        RegexOption.IGNORE_CASE,
    )
    fun noDecisionNeeded(text: String) = resolved.containsMatchIn(text)

    fun canShare(item: TaskItem) = item.source != "pc" && item.article == null && !isNotice(item)

    fun filter(rows: List<TaskItem>, filter: String): List<TaskItem> = when (filter) {
        "all", "" -> rows.toList()
        "notices" -> rows.filter(::isNotice).sortedByDescending { it.updatedAt }
        "saved" -> rows.filter { it.source == "pc" && it.status != "done" }.sortedByDescending { it.updatedAt }
        "open" -> rows.filter { canShare(it) && it.status != "done" }
        "done" -> rows.filter { !isNotice(it) && it.status == "done" }
        else -> rows.filter { canShare(it) && it.status == filter }
    }

    /** Separate bounds for the inbox and work. Reject a write that would evict unfinished work. */
    fun retain(rows: List<TaskItem>, limit: Int): List<TaskItem>? {
        if (rows.size <= limit) return rows
        val (notices, work) = rows.partition(::isNotice)
        val (done, open) = work.partition { it.status == "done" }
        if (open.size > limit) return null
        val keep = open.toMutableSet()
        keep.addAll(done.sortedByDescending { it.updatedAt }.take(limit - open.size))
        keep.addAll(notices.sortedByDescending { it.updatedAt }.take(limit))
        return rows.filter { it in keep }
    }

    fun isDecision(label: String, approve: Boolean): Boolean =
        label.trim().lowercase() in (if (approve) once else deny)

    fun canDecide(id: String, active: String?, displayed: String, state: String, now: Long, expires: Long) =
        id.isNotEmpty() && id == active && id == displayed && state == "pending" && now < expires

    fun standbyLabel(connection: String, listening: Boolean) = when {
        connection == "connected" && listening -> "HEY EDDY  ·  EDDY ƠI"
        connection == "connected" -> "SẴN SÀNG  ·  CHẠM ĐỂ GỌI"
        connection in setOf("connecting", "starting", "reconnecting") -> "ĐANG NỐI MUSE…"
        connection == "unpaired" -> "CHƯA GHÉP VỚI MUSE"
        else -> "MUSE CHƯA KẾT NỐI"
    }
}
