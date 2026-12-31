package com.tonybenoy.smbdrop.smb

import com.tonybenoy.smbdrop.data.Destination
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/**
 * Runs deletes and their Undo window on [scope], not on the screen that asked, so leaving that
 * screen neither takes Undo away nor skips the permanent removal.
 */
class Deletions(private val scope: CoroutineScope, private val store: (Destination) -> TrashStore) {
    class Offer(val message: String) {
        internal val choice = CompletableDeferred<Boolean>()
        fun undo() { choice.complete(true) }
    }

    /** Deletes that can still be undone, newest last. */
    val offers = MutableStateFlow<List<Offer>>(emptyList())
    /** Goes up after each Undo, so that screens reload. */
    val restored = MutableStateFlow(0)
    /** How many items the last Undo couldn't put back; 0 once shown. */
    val lost = MutableStateFlow(0)

    /**
     * Run [move], then offer Undo for [windowMs]. If [d] doesn't keep deleted files, they are
     * removed for good once the offer ends. The result is ready as soon as the move is done.
     */
    fun delete(d: Destination, windowMs: Long, message: (Trash.Moved) -> String, move: (TrashStore) -> Trash.Moved): Deferred<Trash.Moved> =
        scope.async(Dispatchers.IO) {
            val s = store(d)
            val moved = move(s)
            if (moved.items.isNotEmpty()) {
                val offer = Offer(message(moved))
                offers.update { it + offer }
                scope.launch(Dispatchers.IO) { finish(d, s, moved.items, offer, windowMs) }
            }
            moved
        }

    private suspend fun finish(d: Destination, s: TrashStore, items: List<Deleted>, offer: Offer, windowMs: Long) {
        val undone = withTimeoutOrNull(windowMs) { offer.choice.await() }
            ?: !offer.choice.complete(false)     // false only if Undo got in just as time ran out
        offers.update { it - offer }
        if (undone) {
            lost.value = items.count { runCatching { Trash.restore(s, it) }.isFailure }
            restored.update { it + 1 }
        } else if (!d.keepDeleted) items.forEach { runCatching { Trash.deleteForever(s, it) } }
    }
}
