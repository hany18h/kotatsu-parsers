package org.koitharu.kotatsu.parsers.site.ar

/** Match the host browser engine while keeping the selected mobile/desktop profile. */
internal fun readerUserAgent(configured: String, browser: String): String {
    val chrome = Regex("Chrome/([\\d.]+)")
    val engine = chrome.find(browser)?.groupValues?.get(1) ?: return configured
    return configured.replace(chrome, "Chrome/$engine")
}
