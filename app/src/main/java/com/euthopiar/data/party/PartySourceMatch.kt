package com.euthopiar.data.party

import com.euthopiar.ui.player.ServerSourceOption

/**
 * Matches an inviter/host's [PartyStream] against the guest's resolved [ServerSourceOption] list,
 * prioritizing exact URL, then matching addon + language, then addon/name similarity.
 */
object PartySourceMatch {
    fun findBestServer(
        servers: List<ServerSourceOption>,
        stream: PartyStream,
    ): ServerSourceOption? {
        if (servers.isEmpty()) return null

        // 1. Exact stream URL match
        servers.firstOrNull { it.streamSource.url == stream.url }?.let { return it }

        val targetAddon = stream.addonName.trim().lowercase()
        val targetLang = stream.language?.trim()?.lowercase().orEmpty()
        val targetAudioLangs = stream.audioLanguages.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
        val targetName = stream.name?.trim()?.lowercase().orEmpty()

        return servers
            .map { option ->
                var score = 0
                val optAddons = (option.addonNames + listOfNotNull(option.primaryServer, option.subServer, option.serverName))
                    .map { it.trim().lowercase() }
                if (targetAddon.isNotEmpty() && optAddons.any { it.contains(targetAddon) || targetAddon.contains(it) }) {
                    score += 50
                }

                val optLang = option.languageBadge?.trim()?.lowercase().orEmpty()
                val optAudioLangs = option.audioLanguages.map { it.trim().lowercase() }.toSet()
                if (targetLang.isNotEmpty() && (optLang == targetLang || targetLang in optAudioLangs)) {
                    score += 40
                } else if (targetAudioLangs.isNotEmpty() && optAudioLangs.any { it in targetAudioLangs }) {
                    score += 30
                }

                if (targetName.isNotEmpty() && option.serverName.trim().lowercase() == targetName) {
                    score += 20
                }
                option to score
            }
            .filter { it.second >= 50 }
            .maxByOrNull { it.second }
            ?.first
    }
}
