package com.tlmc.player.data.model

enum class ServerType {
    WEBDAV,
    ALIST
}

data class ServerConfig(
    val url: String = "https://dav.thdisc.com",
    val username: String = "patchouli",
    val password: String = "knowledge",
    val type: ServerType = ServerType.WEBDAV,
    val name: String = ""
) {
    val isAlist: Boolean
        get() = type == ServerType.ALIST

    val displayName: String
        get() = name.ifBlank {
            when (type) {
                ServerType.WEBDAV -> "WebDAV"
                ServerType.ALIST -> "AList"
            }
        }

    companion object {
        val PRESET_WEBDAV = ServerConfig(
            url = "https://dav.thdisc.com",
            username = "patchouli",
            password = "knowledge",
            type = ServerType.WEBDAV,
            name = "THDisc WebDAV"
        )

        val PRESET_ALIST = ServerConfig(
            url = "https://alist.thdisc.tk",
            username = "",
            password = "",
            type = ServerType.ALIST,
            name = "THDisc AList"
        )

        val PRESETS = listOf(PRESET_WEBDAV, PRESET_ALIST)
    }
}

