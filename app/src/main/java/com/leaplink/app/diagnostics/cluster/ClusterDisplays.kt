package com.leaplink.app.diagnostics.cluster

import android.content.Context
import android.hardware.display.DisplayManager
import android.util.DisplayMetrics
import android.view.Display

/** Um display como o Android o descreve, sem privilégios extras. */
data class ClusterDisplayInfo(
    val id: Int,
    val name: String,
    val width: Int,
    val height: Int,
    val densityDpi: Int,
    val flags: Int,
    val state: Int,
    val valid: Boolean,
    val presentation: Boolean,
    val refreshRate: Float,
) {
    val isDefault: Boolean get() = id == Display.DEFAULT_DISPLAY

    fun describe(): String =
        "id=$id nome=\"$name\" ${width}x$height ${densityDpi}dpi ${"%.1f".format(refreshRate)}Hz " +
            "flags=0x${Integer.toHexString(flags)}(${ClusterDisplaySelection.flagNames(flags)}) " +
            "estado=${ClusterDisplaySelection.stateName(state)} válido=$valid apresentação=$presentation" +
            if (isDefault) " (principal)" else ""
}

/** A escolha do display de destino. Nunca cai no principal. */
object ClusterDisplaySelection {
    /** O ID que o launcher analisado (PaopaoYouth) usa; ainda precisa ser confirmado neste carro. */
    const val LAUNCHER_DISPLAY_ID = 2

    sealed class Result {
        data class Chosen(val id: Int, val reason: String) : Result()
        data class NeedsChoice(val ids: List<Int>, val reason: String) : Result()
        data class None(val reason: String) : Result()
    }

    fun select(displays: List<ClusterDisplayInfo>, userChoice: Int?): Result {
        val secondary = displays.filter { !it.isDefault }
        val usable = secondary.filter { it.valid }
        if (userChoice != null) {
            val chosen = usable.firstOrNull { it.id == userChoice }
            return if (chosen != null) {
                Result.Chosen(chosen.id, "escolhido no diagnóstico entre ${usable.size} display(s) secundário(s)" + launcherNote(chosen.id))
            } else {
                Result.NeedsChoice(usable.map { it.id }, "o display escolhido ($userChoice) não está mais disponível")
            }
        }
        return when (usable.size) {
            0 -> Result.None(
                if (secondary.isEmpty()) "nenhum display secundário; o principal não é usado como destino"
                else "displays secundários inválidos: ${secondary.joinToString { it.id.toString() }}",
            )
            1 -> Result.Chosen(usable[0].id, "único display secundário válido" + launcherNote(usable[0].id))
            else -> Result.NeedsChoice(usable.map { it.id }, "${usable.size} displays secundários; escolha um no diagnóstico")
        }
    }

    private fun launcherNote(id: Int) =
        if (id == LAUNCHER_DISPLAY_ID) "; é o mesmo ID usado pelo launcher analisado" else "; o launcher analisado usa o ID $LAUNCHER_DISPLAY_ID"

    fun flagNames(flags: Int): String {
        val names = listOf(
            Display.FLAG_SUPPORTS_PROTECTED_BUFFERS to "protegido",
            Display.FLAG_SECURE to "seguro",
            Display.FLAG_PRIVATE to "privado",
            Display.FLAG_PRESENTATION to "apresentação",
            Display.FLAG_ROUND to "redondo",
        ).filter { flags and it.first != 0 }.map { it.second }
        val known = Display.FLAG_SUPPORTS_PROTECTED_BUFFERS or Display.FLAG_SECURE or Display.FLAG_PRIVATE or
            Display.FLAG_PRESENTATION or Display.FLAG_ROUND
        val other = flags and known.inv()
        return (names + if (other != 0) listOf("outros=0x${Integer.toHexString(other)}") else emptyList())
            .ifEmpty { listOf("nenhum") }.joinToString("|")
    }

    fun stateName(state: Int): String = when (state) {
        Display.STATE_OFF -> "desligado"
        Display.STATE_ON -> "ligado"
        Display.STATE_DOZE -> "doze"
        Display.STATE_DOZE_SUSPEND -> "doze-suspenso"
        Display.STATE_VR -> "vr"
        Display.STATE_ON_SUSPEND -> "ligado-suspenso"
        else -> "desconhecido($state)"
    }

    /** Lista os displays pelo DisplayManager. */
    fun enumerate(context: Context): List<ClusterDisplayInfo> {
        val manager = context.getSystemService(DisplayManager::class.java) ?: return emptyList()
        val presentation = manager.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION).map { it.displayId }.toSet()
        return manager.displays.map { display ->
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            display.getRealMetrics(metrics)
            ClusterDisplayInfo(
                id = display.displayId,
                name = display.name.orEmpty(),
                width = metrics.widthPixels,
                height = metrics.heightPixels,
                densityDpi = metrics.densityDpi,
                flags = display.flags,
                state = display.state,
                valid = display.isValid,
                presentation = display.displayId in presentation,
                refreshRate = display.refreshRate,
            )
        }.sortedBy { it.id }
    }
}
