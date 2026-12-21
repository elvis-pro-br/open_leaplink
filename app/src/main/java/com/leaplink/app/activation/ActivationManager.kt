package com.leaplink.app.activation

import android.content.Context
import com.leaplink.app.diagnostics.OalLog
import com.leaplink.app.transport.usb.carplay.CarPlayAuthIdentity
import java.util.Base64
import java.util.Date
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Estado da ativação, observado pelo portão ([com.leaplink.app.access.VinGateActivity]). */
sealed interface ActivationState {
    data object Loading : ActivationState
    /** Primeiro uso: tela de Bem-vindo. [message] traz o motivo de uma tentativa falha. */
    data class NeedsActivation(val vin: String?, val message: String? = null) : ActivationState
    data object Activating : ActivationState
    /** Ativado e dentro da validade: o app funciona. */
    data object Active : ActivationState
    /** Acesso revogado pelo servidor — única situação que mostra erro ao usuário. */
    data object Revoked : ActivationState
    /** Mais de 72h sem validação: o app bloqueia até conseguir revalidar. */
    data object Blocked : ActivationState
}

/**
 * Orquestra a ativação e a revalidação do LeapLink contra o servidor `leapativa`.
 *
 * - **Primeiro uso:** a tela de Bem-vindo chama [activate], que lê o VIN, gera as
 *   chaves no Keystore, fala com o servidor, importa a identidade de acessório
 *   embrulhada e guarda a licença.
 * - **Depois:** [startBackgroundValidation] revalida a cada 24h, em segundo plano
 *   e sem incomodar o usuário. Falha de rede é tolerada por até 72h (janela de
 *   graça); passou disso, [ActivationState.Blocked]. Se o servidor **revoga**, vai
 *   para [ActivationState.Revoked] e apaga as chaves.
 *
 * Substitui o antigo portão por lista de VINs embutida ([access.bin]).
 */
object ActivationManager {
    private const val TAG = "Activation"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private val mutable = MutableStateFlow<ActivationState>(ActivationState.Loading)
    val state = mutable.asStateFlow()

    @Volatile private var app: Context? = null
    @Volatile private var store: ActivationStore? = null
    @Volatile private var started = false

    val allowed: Boolean get() = state.value is ActivationState.Active
    val vehicleIdentifier: String? get() = store?.vin ?: app?.let { VehicleVin.observed(it) }

    @Synchronized
    fun initialize(context: Context) {
        if (app != null) return
        val appContext = context.applicationContext
        app = appContext
        store = ActivationStore(appContext)
        scope.launch {
            ActivationKeystore.purgeStale()
            evaluate()
        }
    }

    /** Reavalia o estado atual (ex.: ao reabrir o portão). */
    fun retry() {
        scope.launch { evaluate() }
    }

    /** A identidade do CarPlay quando ativado; `null` deixa o CarPlay cair na sintética. */
    fun carPlayIdentity(): CarPlayAuthIdentity? {
        val s = store ?: return null
        if (!allowed || !ActivationKeystore.hasAccessory()) return null
        val cert = s.accessoryCert() ?: return null
        return runCatching { ActivatedVmfiIdentity(cert) }.getOrNull()
    }

    // ── primeiro uso ──────────────────────────────────────────────────────

    /** A última tentativa recebeu 409 `substituida`: a chave desta central não vale mais. */
    @Volatile private var supersededSeen = false

    /**
     * Ativa. Se o servidor disser que a chave desta central foi substituída por outra
     * (reinstalação, outra central no mesmo VIN), apaga as chaves e tenta uma vez com
     * chaves novas: a chave mais nova sempre assume o VIN no servidor.
     */
    suspend fun activate() {
        supersededSeen = false
        activateOnce()
        if (supersededSeen) {
            supersededSeen = false
            resetForNewKey("chave substituída no servidor; gerando chaves novas")
            activateOnce()
        }
    }

    private fun resetForNewKey(reason: String) {
        ActivationKeystore.clear(reason)
        store?.clear()
        OalLog.w(TAG, reason)
    }

    // Chamado pela tela num lifecycleScope (Main): rede e Keystore vão para IO, senão
    // o HTTP lança NetworkOnMainThreadException e aparece como "sem conexão".
    private suspend fun activateOnce() = withContext(Dispatchers.IO) { mutex.withLock {
        val context = app ?: return@withLock
        val s = store ?: return@withLock
        if (!ActivationConfig.isConfigured) { mutable.value = ActivationState.Active; return@withLock }
        mutable.value = ActivationState.Activating
        val vin = VehicleVin.observed(context)
        if (vin == null) {
            mutable.value = ActivationState.NeedsActivation(null, "Não foi possível ler o VIN do veículo.")
            return@withLock
        }
        try {
            val deviceSpki = ActivationKeystore.ensureDeviceKey()
            val wrapSpki = ActivationKeystore.ensureWrapKey().encoded
            val nonce = requestNonce(vin) ?: run {
                mutable.value = ActivationState.NeedsActivation(vin,
                    "Este veículo ainda não está liberado para ativação.")
                return@withLock
            }
            val message = ActivationProtocol.activationMessage(nonce, vin, deviceSpki, wrapSpki)
            val sig = ActivationKeystore.signDevice(message)
            val seal = ActivationProtocol.seal(ActivationConfig.sealKey, message)
            val body = JSONObject()
                .put("vin", vin).put("nonce", nonce)
                .put("device_spki", b64(deviceSpki)).put("wrap_spki", b64(wrapSpki))
                .put("sig", b64(sig)).put("relogio_ms", System.currentTimeMillis())
            val resp = withContext(Dispatchers.IO) { ActivationHttp.post("/ativar", body, seal) }
            if (resp.code != 200) {
                if (resp.code == 409 && resp.body.optString("erro") == "substituida") supersededSeen = true
                mutable.value = ActivationState.NeedsActivation(vin, activateError(resp.code, resp.body))
                return@withLock
            }
            val wrapped = Base64.getDecoder().decode(resp.body.getString("wrapped_key"))
            val accessory = Base64.getDecoder().decode(resp.body.getString("accessory_cert"))
            val license = Base64.getDecoder().decode(resp.body.getString("license"))
            val expires = resp.body.optLong("license_expires", 0)
            if (!ActivationKeystore.importAccessory(wrapped)) {
                mutable.value = ActivationState.NeedsActivation(vin,
                    "Não foi possível instalar a licença neste veículo.")
                return@withLock
            }
            val invalid = ActivationProtocol.validateLicense(license, ActivationConfig.caPublicKey!!, vin, Date())
            if (invalid != null) {
                OalLog.w(TAG, "licença recusada motivo=$invalid ${skewDetail(license)}")
                reportFailure(vin, invalid, skewDetail(license))
                mutable.value = ActivationState.NeedsActivation(vin, "Licença inválida ($invalid).")
                return@withLock
            }
            reportSkew(vin, license)
            ActivationKeystore.selfTestAccessory(accessory)
            s.saveActivation(vin, accessory, license, expires, now())
            OalLog.i(TAG, "ativado vin=$vin licenca_ate=$expires")
            mutable.value = ActivationState.Active
            ensureBackground()
        } catch (e: ActivationHttp.NetworkError) {
            OalLog.w(TAG, "ativação sem rede=${e.message}")
            mutable.value = ActivationState.NeedsActivation(vin,
                "Sem conexão com o servidor de ativação. Verifique a internet e tente de novo.")
        } catch (e: Exception) {
            OalLog.w(TAG, "ativação falhou=${e.javaClass.simpleName}")
            mutable.value = ActivationState.NeedsActivation(vin, "Falha ao ativar. Tente novamente.")
        }
    } }

    // ── avaliação e revalidação ─────────────────────────────────────────────

    private suspend fun evaluate() = mutex.withLock {
        val s = store ?: return@withLock
        if (!ActivationConfig.isConfigured) {
            OalLog.w(TAG, "ativação não configurada neste build — portão aberto")
            mutable.value = ActivationState.Active; return@withLock
        }
        if (s.isRevoked) { mutable.value = ActivationState.Revoked; return@withLock }
        if (!s.isActivated) {
            mutable.value = ActivationState.NeedsActivation(app?.let { VehicleVin.observed(it) })
            return@withLock
        }
        val age = now() - s.lastValidated
        val licenseOk = s.license()?.let {
            ActivationProtocol.validateLicense(it, ActivationConfig.caPublicKey!!, s.vin ?: "", Date()) == null
        } == true
        if (licenseOk && age < ActivationConfig.VALIDATE_EVERY_MS) {
            mutable.value = ActivationState.Active
        } else {
            mutable.value = when (validateOnline(s)) {
                Validation.OK -> ActivationState.Active
                Validation.REVOKED -> { revoke(); ActivationState.Revoked }
                Validation.SUPERSEDED -> superseded(s)
                Validation.NETWORK -> if (age < ActivationConfig.GRACE_MS && licenseOk)
                    ActivationState.Active else ActivationState.Blocked
            }
        }
        ensureBackground()
    }

    private enum class Validation { OK, REVOKED, SUPERSEDED, NETWORK }

    /**
     * Outra chave assumiu o VIN e esta foi recusada pelo servidor: apaga as chaves e
     * ativa de novo com chaves novas, sem tela de erro (a mais nova sempre vale).
     */
    private fun superseded(s: ActivationStore): ActivationState {
        val vin = s.vin
        resetForNewKey("chave desta central substituída no servidor; reativando com chaves novas")
        scope.launch { activate() }
        return ActivationState.NeedsActivation(vin)
    }

    private suspend fun validateOnline(s: ActivationStore): Validation {
        val vin = s.vin ?: return Validation.REVOKED
        return try {
            val nonceResp = withContext(Dispatchers.IO) {
                ActivationHttp.post("/nonce", JSONObject().put("vin", vin).put("relogio_ms", System.currentTimeMillis()))
            }
            if (nonceResp.code == 403) return Validation.REVOKED
            if (nonceResp.code != 200) return Validation.NETWORK
            val nonce = nonceResp.body.getString("nonce")
            val deviceSpki = ActivationKeystore.ensureDeviceKey()
            val message = ActivationProtocol.renewalMessage(nonce, vin, deviceSpki)
            val body = JSONObject().put("vin", vin).put("nonce", nonce)
                .put("device_spki", b64(deviceSpki)).put("sig", b64(ActivationKeystore.signDevice(message)))
                .put("relogio_ms", System.currentTimeMillis())
            val seal = ActivationProtocol.seal(ActivationConfig.sealKey, message)
            val resp = withContext(Dispatchers.IO) { ActivationHttp.post("/renovar", body, seal) }
            when (resp.code) {
                200 -> {
                    val license = Base64.getDecoder().decode(resp.body.getString("license"))
                    val expires = resp.body.optLong("license_expires", 0)
                    val invalid = ActivationProtocol.validateLicense(license, ActivationConfig.caPublicKey!!, vin, Date())
                    if (invalid == null) {
                        reportSkew(vin, license)
                        s.saveValidated(license, expires, now()); Validation.OK
                    } else {
                        OalLog.w(TAG, "renovação: licença recusada motivo=$invalid ${skewDetail(license)}")
                        reportFailure(vin, invalid, skewDetail(license))
                        Validation.NETWORK
                    }
                }
                403 -> Validation.REVOKED
                409 -> if (resp.body.optString("erro") == "substituida") Validation.SUPERSEDED else Validation.NETWORK
                else -> Validation.NETWORK
            }
        } catch (e: ActivationHttp.NetworkError) {
            Validation.NETWORK
        } catch (e: Exception) {
            OalLog.w(TAG, "revalidação falhou=${e.javaClass.simpleName}"); Validation.NETWORK
        }
    }

    private fun skewDetail(license: ByteArray): String =
        "desvio_s=${ActivationProtocol.clockSkewMs(license, Date())?.div(1000) ?: "?"}"

    /** Relógio fora da validade mas dentro da tolerância: passa, e o servidor registra. */
    private fun reportSkew(vin: String, license: ByteArray) {
        val skew = ActivationProtocol.clockSkewMs(license, Date()) ?: return
        if (skew == 0L) return
        OalLog.w(TAG, "relógio da central fora da validade da licença desvio_s=${skew / 1000}; tolerado")
        reportFailure(vin, "relogio_desajustado", "desvio_s=${skew / 1000}", uploadTelemetry = false)
    }

    /**
     * Registra no servidor uma falha que só o app vê e, por padrão, manda a
     * telemetria na hora, para o log chegar junto. Nunca bloqueia nem falha a ativação.
     */
    private fun reportFailure(vin: String, motivo: String, detalhe: String, uploadTelemetry: Boolean = true) {
        scope.launch {
            runCatching {
                ActivationHttp.post("/falha", JSONObject().put("vin", vin).put("motivo", motivo)
                    .put("detalhe", detalhe).put("versao", com.leaplink.app.BuildConfig.VERSION_NAME)
                    .put("relogio_ms", System.currentTimeMillis()))
            }.onFailure { OalLog.w(TAG, "falha não registrada no servidor=${it.javaClass.simpleName}") }
        }
    }

    private fun revoke() {
        store?.markRevoked()
        ActivationKeystore.clear()
        OalLog.w(TAG, "acesso revogado — chaves apagadas")
    }

    private fun ensureBackground() {
        if (started) return
        started = true
        startBackgroundValidation()
    }

    /** Laço de revalidação a cada 24h, silencioso; só bloqueia/revoga quando precisa. */
    private fun startBackgroundValidation() = scope.launch {
        while (isActive) {
            delay(ActivationConfig.VALIDATE_EVERY_MS)
            val s = store ?: continue
            if (!ActivationConfig.isConfigured || s.isRevoked || !s.isActivated) continue
            mutex.withLock {
                when (validateOnline(s)) {
                    Validation.OK -> if (mutable.value == ActivationState.Blocked) mutable.value = ActivationState.Active
                    Validation.REVOKED -> { revoke(); mutable.value = ActivationState.Revoked }
                    Validation.SUPERSEDED -> mutable.value = superseded(s)
                    Validation.NETWORK ->
                        if (now() - s.lastValidated >= ActivationConfig.GRACE_MS) mutable.value = ActivationState.Blocked
                }
            }
        }
    }

    private fun requestNonce(vin: String): String? {
        val resp = ActivationHttp.post("/nonce", JSONObject().put("vin", vin))
        return if (resp.code == 200) resp.body.getString("nonce") else null
    }

    private fun activateError(code: Int, body: JSONObject): String = when (body.optString("erro")) {
        "ja_ativado" -> "Esta licença já foi ativada em outra central."
        "substituida" -> "Esta central foi substituída por outra no mesmo veículo."
        "janela_fechada" -> "A janela de ativação deste veículo expirou. Fale com o suporte."
        "nao_autorizado" -> "Este veículo não está autorizado."
        "sem_identidade" -> "A licença deste veículo ainda não está pronta no servidor."
        else -> "Não foi possível ativar (código $code)."
    }

    private fun b64(b: ByteArray): String = Base64.getEncoder().encodeToString(b)
    private fun now(): Long = System.currentTimeMillis()
}
