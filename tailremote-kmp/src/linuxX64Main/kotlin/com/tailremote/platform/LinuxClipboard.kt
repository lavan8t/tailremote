@file:OptIn(ExperimentalForeignApi::class)

package com.tailremote.platform

import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.fputs
import platform.posix.pclose
import platform.posix.popen

object LinuxClipboard {
    fun copy(text: String) {
        val pipe = popen("wl-copy", "w") ?: return
        fputs(text, pipe)
        pclose(pipe)
    }
}
