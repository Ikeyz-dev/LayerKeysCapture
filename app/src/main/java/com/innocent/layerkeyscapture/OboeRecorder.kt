package com.innocent.layerkeyscapture

/** Thin JNI wrapper around the Oboe/AAudio mic stream in native-lib.cpp. */
class OboeRecorder {
    companion object {
        init { System.loadLibrary("lkcapture") }
    }

    /** Returns "OK;<rate>;<description>" or "ERR;0;<reason>". Does not start the stream. */
    external fun nOpen(): String
    external fun nStart(): Boolean
    external fun nRead(buf: ShortArray, frames: Int): Int
    external fun nClose()
}
