package com.leaplink.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign

/**
 * O (i) das configurações: a opção mostra só o título, e a explicação abre num
 * diálogo com um botão para fechar (pedido de 20/10: os textos longos enchiam as abas).
 */
@Composable
internal fun SettingInfoButton(title: String, info: String, modifier: Modifier = Modifier) {
    var open by remember { mutableStateOf(false) }
    IconButton(onClick = { open = true }, modifier = modifier.size(48.dp)) {
        Icon(Icons.Outlined.Info, contentDescription = "Sobre $title",
            tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    if (open) AlertDialog(
        onDismissRequest = { open = false },
        title = { Text(title) },
        text = { Text(info, style = MaterialTheme.typography.bodyLarge) },
        confirmButton = { TextButton(onClick = { open = false }) { Text("Fechar") } },
    )
}

/** Título de uma opção com o (i) ao lado, quando há explicação. */
@Composable
internal fun SettingTitle(
    title: String,
    info: String?,
    modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.titleMedium,
) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, style = style)
        if (!info.isNullOrBlank()) SettingInfoButton(title, info)
    }
}

/**
 * Escolha em caixas lado a lado, no modelo do "Tamanho das telas do LeapLink": alvos
 * grandes, fáceis de acertar na central (resolução e quadros por segundo).
 */
@Composable
internal fun <T> BoxChoicePicker(
    title: String,
    info: String?,
    options: List<T>,
    selected: T,
    label: (T) -> String,
    onSelect: (T) -> Unit,
    tagPrefix: String,
    default: T? = null,
    enabled: Boolean = true,
) {
    androidx.compose.foundation.layout.Column(
        Modifier.fillMaxWidth().padding(vertical = 12.dp).testTag("${tagPrefix}Picker"),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        SettingTitle(title, info)
        Text(label(selected) + if (selected == default) " (padrão)" else "", style = MaterialTheme.typography.bodyMedium)
        androidx.compose.foundation.layout.Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            options.forEach { option ->
                val isSelected = option == selected
                Surface(
                    onClick = { if (!isSelected) onSelect(option) },
                    selected = isSelected,
                    enabled = enabled,
                    shape = RoundedCornerShape(12.dp),
                    color = if (isSelected) MaterialTheme.colorScheme.primaryContainer
                            else MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = if (isSelected) MaterialTheme.colorScheme.onPrimaryContainer
                                   else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f).height(76.dp)
                        .semantics { contentDescription = "$title: ${label(option)}" }
                        .testTag("${tagPrefix}_$option"),
                ) {
                    androidx.compose.foundation.layout.Box(contentAlignment = Alignment.Center,
                        modifier = Modifier.padding(horizontal = 8.dp)) {
                        Text(label(option), textAlign = TextAlign.Center,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal)
                    }
                }
            }
        }
    }
}

/**
 * DPI em slider, de [min] a [max] de [step] em [step]; só chama [onCommit] ao soltar
 * (no CarPlay e no Android Auto, aplicar reconecta a projeção).
 */
@Composable
internal fun DpiSlider(
    title: String,
    info: String?,
    saved: Int,
    min: Int,
    max: Int,
    step: Int,
    default: Int,
    onCommit: (Int) -> Unit,
    tag: String,
    enabled: Boolean = true,
    /** Uma linha abaixo do valor, como "Recomendado para 1280×720: 160 ppp". */
    hint: String? = null,
) {
    fun snap(position: Float): Int = com.leaplink.app.video.snapToStep(position, min, max, step)
    var draft by remember(saved) { mutableStateOf(saved.coerceIn(min, max).toFloat()) }
    androidx.compose.foundation.layout.Column(Modifier.fillMaxWidth().padding(vertical = 12.dp).testTag(tag),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        SettingTitle(title, info)
        Text("${draft.toInt()} ppp" + if (draft.toInt() == default) " (padrão)" else "",
            style = MaterialTheme.typography.bodyMedium)
        hint?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        androidx.compose.material3.Slider(
            value = draft,
            onValueChange = { draft = snap(it).toFloat() },
            onValueChangeFinished = { snap(draft).let { if (it != saved) onCommit(it) } },
            valueRange = min.toFloat()..max.toFloat(),
            steps = (max - min) / step - 1,
            enabled = enabled,
            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
        )
    }
}

/** Texto do botão de informação dos buffers de música por cabo (CarPlay e Android Auto). */
internal fun wiredMusicBufferInfo(): String =
    "Acumulador: %d ms. Escolha o alvo de reprodução: quanto de música é guardado antes de tocar. "
        .format(com.leaplink.app.audio.WiredMusicBufferSettings.MAX_PENDING_MS) +
        "Se a música secar, ela volta assim que o alvo enche de novo, sem pular nada do que chegar depois. " +
        "Mais alto aguenta mais atraso do celular; mais baixo deixa o som mais perto da imagem. " +
        "Navegação e assistente usam fila própria de 400 ms; ligação, 60 ms. Vale na próxima conexão."
