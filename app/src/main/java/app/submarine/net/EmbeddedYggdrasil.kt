package app.submarine.net

internal object EmbeddedYggdrasil {
    val available:Boolean by lazy {
        try {
            System.loadLibrary("submarine_ygg")
            true
        } catch (_:UnsatisfiedLinkError) {
            false
        }
    }

    // Pinned public peers over separate transports so one blocked protocol does not isolate the node.
    val bootstrap=listOf(
        "tcp://ygg1.mk16.de:1337?key=0000000087ee9949eeab56bd430ee8f324cad55abf3993ed9b9be63ce693e18a",
        "quic://ip4.fvm.mywire.org:443?key=000000000143db657d1d6f80b5066dd109a4cb31f7dc6cb5d56050fffb014217",
        "tls://91.98.161.68:9001?key=0e638944bfd6b277fa5e0dddbeb4444778eea8bece63a9862c661797022a8f05"
    ).joinToString("\n")

    external fun start(seed:ByteArray,incoming:Int,bootstrap:String,gate:ByteArray,warmRoutes:String):String?
    external fun connected():Boolean
    external fun probePeer(seed:ByteArray,peer:String):Long
    external fun openMedia(call:ByteArray,peer:ByteArray,host:String,port:Int):Int
    external fun mediaActive(call:ByteArray):Boolean
    external fun closeMedia(call:ByteArray)
    external fun stop()
}
