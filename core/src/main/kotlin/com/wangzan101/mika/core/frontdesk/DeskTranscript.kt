package com.wangzan101.mika.core.frontdesk

import com.wangzan101.mika.core.agent.DeskTurn
import com.wangzan101.mika.core.agent.Turn
import java.util.Base64

/**
 * 「对话看起来什么样」的文字:存下的每一轮和此刻在办的事,写成一段给模型看的字。
 * 前台自己看的历史([LlmBrain.seed] 用 [user]、[mika])、任务板([active] 就是 [DeskBoard])和外部入口(别的 AI)拿到的是同一套写法;
 * 以后加新卡片,只要它在这里写成一行,外部就自动看到。不截、不定数:一轮有多长写多长,在办的事走过的每一步都在。
 */
object DeskTranscript {
    /** 一轮里带的文件:[id] 用文件工具取;[kind] 是 file、image、video、audio。 */
    data class Item(val id: String, val name: String, val size: Long?, val kind: String = "file")

    /** 存下的一轮和它带的东西。 */
    data class Row(val turn: Turn, val items: List<Item> = emptyList())

    /** 用户说的话;从别的入口说的,前面标明从哪说的(「(via Claude)」),前台和外部看到的是同一份。 */
    fun user(turn: Turn): String = turn.via?.let { "(via $it) ${turn.userText}" } ?: turn.userText

    /** Mika 在这一轮说的话;一件任务的汇报带上它的编号,追问细节时前台用它整篇读结果和文档。 */
    fun mika(turn: Turn): String {
        val reportOf = turn.deskTasks.singleOrNull()?.takeIf { turn.status == DeskTurn.REPORT_STATUS }
        return reportOf?.let { "${turn.outcome}\n[task_id $it]" } ?: turn.outcome
    }

    /** 一轮写成的几行:谁说了什么、Mika 说了什么(没说成的写原因)、这一轮派出的任务、带的文件。 */
    fun row(row: Row): String = buildList {
        val turn = row.turn
        if (turn.userText.isNotBlank()) add("User${turn.via?.let { " (via $it)" } ?: ""}: ${turn.userText}")
        val failure = DeskTurn.failure(turn) ?: turn.note?.takeIf { !DeskTurn.isDesk(turn) && turn.outcome.isBlank() }
        when {
            turn.outcome.isNotBlank() -> add("Mika: ${mika(turn)}")
            failure != null -> add("Mika could not reply: $failure")
        }
        if (turn.status == DeskTurn.STATUS) turn.deskTasks.forEach { add("  started task_id $it") }
        row.items.forEach { add("  ${it.kind} ${it.id}: ${it.name}${it.size?.let { s -> " (${bytes(s)})" } ?: ""}") }
    }.joinToString("\n")

    /** 此刻在办的事:和前台每轮看的任务板同一份;没有时为 null。 */
    fun active(views: List<DeskTaskView>): String? = DeskBoard.render(views)

    /** 整段:存下的各轮(旧的在前)和在办的事。 */
    fun render(rows: List<Row>, views: List<DeskTaskView>): String = listOfNotNull(
        rows.map(::row).filter { it.isNotBlank() }.joinToString("\n").takeIf { it.isNotBlank() },
        active(views)?.let { "In progress:\n$it" },
    ).joinToString("\n\n")

    private fun bytes(n: Long): String = when {
        n >= 1L shl 20 -> String.format(java.util.Locale.ROOT, "%.1f MB", n / 1048576.0)
        n >= 1L shl 10 -> String.format(java.util.Locale.ROOT, "%.0f KB", n / 1024.0)
        else -> "$n B"
    }
}

/**
 * 外部入口按游标看「上次之后」的新东西:新存下的轮次、在办的事新走的步、状态变了的、等用户的。一步不丢,也不定数。
 * 游标记的是看到第几轮、每件在办的事看到第几步和当时的状态;对话被改短了(编辑重发、截掉)就从头给。
 */
object DeskFeed {
    /** 看到哪了。 */
    data class Cursor(val turns: Int, val tasks: Map<String, Seen> = emptyMap()) {
        data class Seen(val steps: Int, val state: String)

        /** 写成对方带回来的一串字。 */
        fun encode(): String {
            val body = buildString {
                append(turns)
                tasks.forEach { (id, s) -> append(';').append(id).append('=').append(s.steps).append(':').append(s.state) }
            }
            return Base64.getUrlEncoder().withoutPadding().encodeToString(body.toByteArray(Charsets.UTF_8))
        }

        companion object {
            /** 认不出的游标当成没带(从头给)。 */
            fun decode(text: String?): Cursor? = runCatching {
                val body = String(Base64.getUrlDecoder().decode(text!!.trim()), Charsets.UTF_8)
                val parts = body.split(';')
                val tasks = parts.drop(1).associate { p ->
                    val (id, rest) = p.split('=', limit = 2)
                    val (steps, state) = rest.split(':', limit = 2)
                    id to Seen(steps.toInt(), state)
                }
                Cursor(parts[0].toInt().also { require(it >= 0) }, tasks)
            }.getOrNull()
        }
    }

    /** [since] 之后的新东西。[text] 为空串时没有新东西;[urgent]:有值得马上叫醒调用方的(Mika 说了话、有事等用户、做完了)。 */
    data class Delta(val text: String, val urgent: Boolean, val cursor: Cursor)

    /** 此刻看到哪了。 */
    fun cursor(rows: List<DeskTranscript.Row>, views: List<DeskTaskView>): Cursor =
        Cursor(rows.size, views.associate { it.taskId to Cursor.Seen(it.steps.size, key(it)) })

    fun since(rows: List<DeskTranscript.Row>, views: List<DeskTaskView>, since: Cursor?): Delta {
        val now = cursor(rows, views)
        val from = since?.turns?.takeIf { it <= rows.size } ?: 0
        val fresh = rows.drop(from)
        val restart = since == null || since.turns > rows.size
        val lines = mutableListOf<String>()
        var urgent = fresh.any { it.turn.outcome.isNotBlank() || DeskTurn.failure(it.turn) != null }
        fresh.map(DeskTranscript::row).filter { it.isNotBlank() }.takeIf { it.isNotEmpty() }?.let { lines += it.joinToString("\n") }
        val changed = views.filter { v ->
            val seen = since?.tasks?.get(v.taskId)
            restart || seen == null || seen.state != key(v) || seen.steps != v.steps.size
        }
        changed.forEach { v ->
            val seen = since?.tasks?.get(v.taskId)
            if (!restart && seen != null && seen.state == key(v) && v.state != DeskTaskPhase.NeedsYou) {
                // 只是又走了几步:列出新的这几步,不单独叫醒
                v.steps.drop(seen.steps).takeIf { it.isNotEmpty() }?.let { steps ->
                    lines += "- task_id ${v.taskId} · ${v.title} · new steps: " + steps.joinToString(" → ") { it.text }
                }
            } else {
                if (v.state != DeskTaskPhase.Running && v.state != DeskTaskPhase.Queued) urgent = true
                DeskBoard.render(listOf(v))?.let { lines += it }
            }
        }
        // 上次在办、这次不在板上的(收掉了):结局在新存下的轮次里
        return Delta(lines.joinToString("\n"), urgent, now)
    }

    /** 一件事此刻的状态记成一个词,变了就算有新东西:阶段、排第几、在等的事。 */
    private fun key(v: DeskTaskView): String =
        listOfNotNull(v.state.name, v.position?.toString(), v.need?.let(::needKey)).joinToString(".")

    /** 题干相同也可能换了选项。按显示顺序编码，保留每项的边界，游标里只放摘要。 */
    private fun needKey(need: DeskNeed): String {
        val question = buildString {
            for (part in listOf(need.prompt.orEmpty(), need.action?.name.orEmpty()) + need.options.orEmpty()) {
                append(part.length).append(':').append(part)
            }
        }
        val hash = java.security.MessageDigest.getInstance("SHA-256").digest(question.toByteArray())
        return Base64.getUrlEncoder().withoutPadding().encodeToString(hash.copyOf(12))
    }
}
