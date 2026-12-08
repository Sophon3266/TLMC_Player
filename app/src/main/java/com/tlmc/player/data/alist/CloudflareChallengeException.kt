package com.tlmc.player.data.alist

class CloudflareChallengeException(
    val challengeUrl: String,
    message: String = "该站点开启了 Cloudflare 人机验证，请在内置浏览器中完成验证后重试"
) : Exception(message)
