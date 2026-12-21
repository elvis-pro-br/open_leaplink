package com.leaplink.app.video

data class C10VideoProfile(val codec: String, val resolution: String, val width: Int,
    val height: Int, val fps: Int)

/** Escolhe uma configuração suportada, sem ultrapassar a tela 2.5K do C10. */
object C10VideoPolicy {
    const val MAX_WIDTH = 2560
    const val MAX_HEIGHT = 1440
    private val tiers = listOf(
        Triple("1440p", 2560, 1440), Triple("1080p", 1920, 1080),
        Triple("720p", 1280, 720), Triple("480p", 800, 480),
    )

    fun select(panelWidth: Int, panelHeight: Int, supported: List<C10VideoProfile>): C10VideoProfile {
        val longSide = maxOf(panelWidth, panelHeight).coerceIn(800, MAX_WIDTH)
        val shortSide = minOf(panelWidth, panelHeight).coerceIn(480, MAX_HEIGHT)
        val target = tiers.firstOrNull { (_, w, h) -> w <= longSide && h <= shortSide }
            ?: tiers.last()
        return supported.filter { it.width <= target.second && it.height <= target.third &&
            it.width <= MAX_WIDTH && it.height <= MAX_HEIGHT && it.fps in listOf(30, 60) }
            // Na mesma resolução o HEVC vence: o celular manda menos bits pela mesma
            // imagem e o `c2.qti.hevc.decoder` do SA8155P decodifica por hardware.
            .maxWithOrNull(compareBy<C10VideoProfile> { it.width * it.height }
                .thenBy { if (it.codec == "h265") 1 else 0 }
                .thenBy { it.fps })
            ?: C10VideoProfile("h264", "480p", 800, 480, 30)
    }
}
