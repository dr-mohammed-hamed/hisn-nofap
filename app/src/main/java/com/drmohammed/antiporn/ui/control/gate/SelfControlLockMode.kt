package com.drmohammed.antiporn.ui.control.gate

enum class SelfControlLockMode(val storageKey: String) {
    NONE("none"),
    TEXT_CHALLENGE("text_challenge"),
    PIN("pin"),
    QR("qr");

    companion object {
        fun fromKey(raw: String?): SelfControlLockMode =
            entries.firstOrNull { it.storageKey == raw } ?: NONE
    }
}
