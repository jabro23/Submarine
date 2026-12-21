package app.submarine.port

import app.submarine.net.DirectReceiptWindow

class AppleDirectReceiptWindow {
    private val window = DirectReceiptWindow()

    fun record(id: String, now: Long) = window.record(id, now)
    fun accepts(id: String, now: Long): Boolean = window.accepts(id, now)
    fun remove(id: String) = window.remove(id)
    fun expire(now: Long) = window.expire(now)
}
