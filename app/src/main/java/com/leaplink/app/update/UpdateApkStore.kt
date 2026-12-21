package com.leaplink.app.update

import com.leaplink.app.diagnostics.OalLog
import java.io.File

/**
 * Onde o APK da autoatualização fica, e quem o apaga.
 *
 * Um diretório só, `cacheDir/update`, e nada mais escreve nele — é o que
 * permite varrer por "tudo que estiver aqui" em vez de caçar um nome de
 * arquivo que pode ter mudado entre versões.
 *
 * ## Por que armazenamento privado
 *
 * O APK **nunca** vai para a pasta Downloads compartilhada. Em
 * armazenamento privado do app, apagar é uma chamada de arquivo comum: sem
 * permissão, sem diálogo, sem dono para contestar. Na Downloads
 * compartilhada, apagar um arquivo de outro dono no Android 11+ exige
 * `MediaStore.createDeleteRequest`, que é exatamente a confirmação que não
 * queremos. `cacheDir` ainda ganha de `filesDir` por ser desalojável pelo
 * sistema sob pressão de armazenamento: se toda varredura daqui falhar, o
 * Android acaba limpando sozinho.
 *
 * ## Quando apagar
 *
 * Assim que a escrita na sessão do `PackageInstaller` terminar — **não**
 * depois da confirmação. Ao fechar o fluxo de `openWrite()` o sistema já
 * copiou o conteúdo para a área de staging dele, e este arquivo virou cópia
 * redundante. O diálogo de confirmação decide se a sessão segue, não de onde
 * vêm os bytes.
 *
 * Esperar pela confirmação é justamente a janela em que o processo morre: o
 * app está substituindo a si mesmo, e código escrito depois do callback de
 * sucesso pode nunca executar. Daí [sweep], chamado de dois lugares que não
 * dependem de o processo anterior ter sobrevivido:
 *
 * - [UpdateCleanupReceiver], em `ACTION_MY_PACKAGE_REPLACED`;
 * - o início do processo, em `OalApplication`.
 *
 * As três chamadas são idempotentes: apagar o que já não existe não é erro.
 *
 * Nada aqui baixa nem instala. É o canto do armazenamento, escrito antes do
 * resto justamente porque a limpeza é a parte que o instalador não consegue
 * garantir sozinho.
 */
object UpdateApkStore {

    /** Subpasta de `cacheDir`. Nome fixo: a varredura depende dele. */
    const val DIR_NAME = "update"

    /** Sufixo dos arquivos que a varredura remove. */
    const val APK_SUFFIX = ".apk"

    private const val TAG = "UpdateApkStore"

    /** O diretório, criado se preciso. `null` quando não dá para criar. */
    fun directory(cacheDir: File): File? {
        val dir = File(cacheDir, DIR_NAME)
        if (dir.isDirectory) return dir
        return if (dir.mkdirs()) dir else {
            OalLog.w(TAG, "Could not create ${dir.path}")
            null
        }
    }

    /**
     * O arquivo onde gravar o APK de [versionCode].
     *
     * O nome traz o versionCode para um download interrompido de uma versão
     * antiga não ser confundido com o atual. Quem for usar deve varrer antes
     * ([sweep]) e apagar depois ([delete]) — o nome é desempate, não
     * controle de ciclo de vida.
     */
    fun apkFile(cacheDir: File, versionCode: Long): File? =
        directory(cacheDir)?.let { File(it, "leaplink-$versionCode$APK_SUFFIX") }

    /**
     * Apaga um arquivo específico.
     *
     * @return true quando, ao retornar, o arquivo não existe — inclusive se
     *         já não existia. É o que interessa a quem chama; "não havia o
     *         que apagar" não é falha.
     */
    fun delete(file: File): Boolean {
        if (!file.exists()) return true
        val gone = file.delete()
        if (gone) OalLog.i(TAG, "Deleted staged installer ${file.name}")
        else OalLog.w(TAG, "Could not delete staged installer ${file.path}")
        return gone
    }

    /**
     * Apaga todo APK deixado no diretório.
     *
     * A rede de segurança. Roda no início do processo e no
     * `MY_PACKAGE_REPLACED`, onde não se sabe se o processo que baixou chegou
     * a limpar — e normalmente ele não chegou, porque a instalação o matou.
     *
     * Remove por sufixo, não por nome: um APK de qualquer versão parada ali é
     * lixo, já que a instalação dele ou terminou (e o sistema tem os bytes) ou
     * não vai terminar. Arquivos sem `.apk` ficam — se algum dia algo mais
     * guardar estado aqui, a varredura não o leva junto por acidente.
     *
     * @return quantos arquivos foram apagados.
     */
    fun sweep(cacheDir: File): Int {
        val dir = File(cacheDir, DIR_NAME)
        if (!dir.isDirectory) return 0
        val leftovers = dir.listFiles { f: File ->
            f.isFile && f.name.endsWith(APK_SUFFIX, ignoreCase = true)
        } ?: return 0
        var removed = 0
        var bytes = 0L
        for (file in leftovers) {
            val size = file.length()
            if (file.delete()) {
                removed++
                bytes += size
            } else {
                OalLog.w(TAG, "Could not delete leftover installer ${file.path}")
            }
        }
        if (removed > 0) {
            OalLog.i(TAG, "Swept $removed leftover installer(s), ${bytes / 1024} KB")
        }
        return removed
    }
}
