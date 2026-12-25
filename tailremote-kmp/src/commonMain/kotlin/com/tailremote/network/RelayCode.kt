package com.tailremote.network

object RelayCode {
    const val DEFAULT_RELAY_BASE = "https://ntfy.sh"

    fun normalizeDigits(raw: String): String? {
        val compact = raw.trim().replace(" ", "").replace("-", "")
        return if ((compact.length == 12 || compact.length == 9) && compact.all { it.isDigit() }) {
            compact
        } else null
    }

    fun format(digits: String): String =
        if (digits.length == 12) digits.chunked(4).joinToString(" ")
        else digits.chunked(3).joinToString(" ")
}
