package com.leaplink.app.ui.settings

import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.leaplink.app.BuildConfig
import com.leaplink.app.diagnostics.DiagnosticLog

/** Embedded in the Sobre tab; scrolling and back navigation belong to SettingsScreen. */
@Composable
internal fun AboutContent(onOpenDiagnostics: () -> Unit) {
    Column(Modifier.fillMaxWidth().testTag("aboutContent"),
        verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text("LeapLink", style = MaterialTheme.typography.headlineLarge)
        Text("Sua multimídia, conectada.", style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("Projeto de integração do Android Auto e do CarPlay à tela multimídia " +
            "dos veículos Leapmotor, com foco no C10. Reúne projeção, ajuste automático " +
            "da imagem e ferramentas de suporte em uma interface simples.",
            style = MaterialTheme.typography.bodyLarge)
        Text("Versão ${BuildConfig.VERSION_NAME}",
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.testTag("aboutVersion"))
        HorizontalDivider()
        DonationContent()
        HorizontalDivider()
        Text("Team", style = MaterialTheme.typography.titleLarge)
        Text("JailLeapSolutions/LeapBrasil", style = MaterialTheme.typography.bodyLarge)
        Text("Desenvolvimento, integração e testes dedicados à comunidade Leapmotor. " +
            "Construído com contribuições de projetos como OpenAutoLink e DiPlay.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        HorizontalDivider()
        Text("Isenção de responsabilidade", style = MaterialTheme.typography.titleLarge)
        Text("Projeto independente, sem vínculo oficial com Leapmotor, Apple ou Google. " +
            "Software em desenvolvimento, fornecido sem garantia de funcionamento ou " +
            "compatibilidade integral. O uso é por conta e responsabilidade do usuário. " +
            "Faça testes e ajustes com o veículo parado, seguindo as orientações do fabricante.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
