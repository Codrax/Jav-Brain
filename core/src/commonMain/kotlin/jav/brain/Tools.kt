package jav.brain

import kotlinx.serialization.Serializable

/** A device the brain can act on, as the proxy reports it. */
@Serializable
data class DeviceInfo(
    val uuid: String,
    val name: String,
    val platform: String? = null,
    val connected: Boolean = false,
    val capabilities: List<String> = emptyList(),
    /** Every enabled + available action ("browser.open", …), from the device's capabilities action. */
    val actions: List<String> = emptyList(),
    /** Hardware name the device reports ("samsung SM-S911B"). */
    val model: String? = null,
) {
    /** "computer" / "phone" for the prompt, so "my PC" and "my phone" can be matched to names like "S23". */
    val kind get() = when (platform?.lowercase()) {
        "android", "ios" -> "phone"
        "linux", "windows", "macos", "mac" -> "computer"
        else -> "device"
    }
}

/** How to call the DCM actions (Jav-DCM/PROTOCOL.md). The model only sees actions the device has. */
object ActionHints {
    val args = mapOf(
        "info.get" to "-> battery, memory, storage, OS",
        "notify.show" to "title?, text",
        "browser.open" to "url",
        "launch.app" to "command (PC) | package (Android)",
        "launch.open" to "path",
        "launch.list" to "query?",
        "clipboard.get" to "", "clipboard.set" to "text",
        "media.key" to "key: play_pause|next|previous|stop",
        "media.volume" to "one of: level 0-100 | change ±% (a bit = 10) | mute true|false|toggle",
        "torch.set" to "on",
        "process.run" to "command",
        "process.list" to "", "process.kill" to "pid",
        "filesystem.list" to "path", "filesystem.read" to "path", "filesystem.write" to "path, text",
        "filesystem.stat" to "path", "filesystem.mkdir" to "path", "filesystem.delete" to "path",
        "screenshot.take" to "",
        "input.text" to "text", "input.key" to "key e.g. ctrl+s", "input.tap" to "x, y",
        "window.list" to "", "window.focus" to "match", "window.desktop" to "match, desktop",
        "window.minimize" to "match", "window.maximize" to "match", "window.geometry" to "match, x?, y?, width?, height?",
        "lock.screen" to "", "poweroff.now" to "", "reboot.now" to "",
        "services.list" to "", "services.status" to "name", "services.control" to "name, op: start|stop|restart",
        "packages.install" to "package", "packages.remove" to "package", "packages.upgrade" to "",
        "android-contacts.search" to "query", "android-call.dial" to "number", "android-call.end" to "",
        "android-message.send" to "to, text", "android-message.list" to "",
        "android-install.uninstall" to "package",
    )
    /** Too heavy or useless for a voice assistant to pick by itself. */
    val hidden = setOf("filesystem.read", "screenshot.take", "android-install.apk", "process.list", "services.list", "window.list", "launch.list")

    fun describe(action: String) = action + "(" + (args[action] ?: "") + ")"
}
