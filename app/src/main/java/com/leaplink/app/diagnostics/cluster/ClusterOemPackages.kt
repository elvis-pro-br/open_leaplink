package com.leaplink.app.diagnostics.cluster

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.os.Process

/**
 * O estado dos pacotes da Leapmotor ligados ao painel, só por leitura do
 * PackageManager (o app declara QUERY_ALL_PACKAGES, então "não instalado" é ausência
 * de fato, não falta de visibilidade).
 *
 * Instalado não quer dizer rodando: no Android 11 o app não vê o processo de outro.
 */
object ClusterOemPackages {
    const val NAVIGATION = "com.neusoft.na.navigation"
    const val AUTOSDK = "com.leapmotor.autosdk.server"
    const val CARCONTROL = "com.leapmotor.carcontrol"
    const val AUTOSDK_ACTION = "com.leapmotor.autosdk.server.action.AUTOSDK_SERVICE"
    const val AUTOSDK_PERMISSION = "com.leapmotor.autosdk.server.USE_SERVICE"

    fun snapshot(context: Context): String {
        val pm = context.packageManager
        val packages = listOf(NAVIGATION, AUTOSDK, CARCONTROL).joinToString("\n") { "  " + describePackage(pm, it) }
        return "pacotes OEM:\n$packages\n  ${describeAutoSdkService(pm)}\n  ${describePermission(context, pm)}\n" +
            "  próprio: pacote=${context.packageName} uid=${Process.myUid()}"
    }

    private fun describePackage(pm: PackageManager, name: String): String = try {
        val info = pm.getPackageInfo(name, 0)
        val app = info.applicationInfo
        val system = app != null && (app.flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0
        @Suppress("DEPRECATION")
        "$name: instalado versão=${info.versionName} (${info.longVersionCode}) uid=${app?.uid} " +
            "ativado=${app?.enabled} sistema=$system"
    } catch (_: PackageManager.NameNotFoundException) {
        "$name: não instalado"
    } catch (t: Throwable) {
        "$name: erro ${t.javaClass.simpleName}: ${t.message}"
    }

    /** O serviço que o bind por action/pacote resolveria, sem fazer o bind. */
    private fun describeAutoSdkService(pm: PackageManager): String = try {
        val found = pm.queryIntentServices(Intent(AUTOSDK_ACTION).setPackage(AUTOSDK), 0)
        if (found.isEmpty()) "serviço AutoSDK: nenhum resolve a action"
        else "serviço AutoSDK: " + found.joinToString { r ->
            val s = r.serviceInfo
            "${s.packageName}/${s.name} exportado=${s.exported} permissão=${s.permission ?: "nenhuma"}"
        }
    } catch (t: Throwable) {
        "serviço AutoSDK: erro ${t.javaClass.simpleName}: ${t.message}"
    }

    /** A permissão USE_SERVICE: se o app a tem e o nível de proteção dela. */
    private fun describePermission(context: Context, pm: PackageManager): String {
        val granted = context.checkSelfPermission(AUTOSDK_PERMISSION) == PackageManager.PERMISSION_GRANTED
        val level = try {
            val info = pm.getPermissionInfo(AUTOSDK_PERMISSION, 0)
            protectionName(info.protectionLevel and PermissionInfo.PROTECTION_MASK_BASE) +
                " (0x${Integer.toHexString(info.protectionLevel)}) definida por ${info.packageName}"
        } catch (_: PackageManager.NameNotFoundException) {
            "não definida no sistema"
        } catch (t: Throwable) {
            "erro ${t.javaClass.simpleName}"
        }
        return "permissão $AUTOSDK_PERMISSION: concedida=$granted nível=$level"
    }

    private fun protectionName(base: Int) = when (base) {
        PermissionInfo.PROTECTION_NORMAL -> "normal"
        PermissionInfo.PROTECTION_DANGEROUS -> "perigosa"
        PermissionInfo.PROTECTION_SIGNATURE -> "assinatura"
        else -> "base=$base"
    }
}
