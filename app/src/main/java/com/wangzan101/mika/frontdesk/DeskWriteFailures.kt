package com.wangzan101.mika.frontdesk

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.IOException

/** send 等待超时后写入仍可能失败。只保留最近的失败编号，供该调用方下一次 read 领取。 */
internal class DeskWriteFailures {
    private data class Failure(val caller: String, val conversation: String, val run: String)
    private val failures = MutableStateFlow<List<Failure>>(emptyList())

    fun launch(scope: CoroutineScope, caller: String, conversation: String, run: String, block: suspend () -> Unit): Job =
        scope.launch {
            try {
                block()
            } catch (_: IOException) {
                failures.update { (it + Failure(caller, conversation, run)).takeLast(64) }
            }
        }

    fun take(caller: String, conversation: String, run: String? = null): Boolean {
        failures.update { current ->
            val failure = current.firstOrNull {
                it.caller == caller && it.conversation == conversation && (run == null || it.run == run)
            } ?: return false
            current - failure
        }
        return true
    }

    fun changes(caller: String, conversation: String) =
        failures.filter { list -> list.any { it.caller == caller && it.conversation == conversation } }.map { }
}
