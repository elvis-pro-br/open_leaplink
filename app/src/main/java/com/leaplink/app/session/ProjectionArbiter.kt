package com.leaplink.app.session

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Quem pode projetar agora: o Android Auto, o CarPlay **ou** o Carlinkit, nunca
 * dois ao mesmo tempo. O AA e o CarPlay dividem o decoder e o `AudioPlayer`; o
 * Carlinkit tem os seus, mas a tela e o áudio do carro são um só.
 *
 * Antes eram checagens separadas em cada ponta (o USB olhava se o CarPlay rodava, o
 * CarPlay olhava se o AA estava em sessão), e entre a checagem e o efeito sobrava
 * uma janela: uma permissão do AA concedida depois de o CarPlay começar a montar
 * ainda abria o acessório. Aqui a reserva é **atômica** e vale até o desmonte
 * terminar de verdade: quem não consegue a reserva não abre endpoint, não monta e
 * não reenumera.
 *
 * Cada reserva tem um token; soltar com um token velho não solta a reserva de uma
 * tentativa nova.
 */
object ProjectionArbiter {
    enum class Owner { ANDROID_AUTO, CARPLAY, CARLINKIT }

    private var owner: Owner? = null
        set(value) {
            field = value
            _holder.value = value
        }
    private var token = 0L

    private val _holder = MutableStateFlow<Owner?>(null)

    /** Quem tem a projeção agora (montando ou projetando), para a tela. */
    val holder: StateFlow<Owner?> = _holder.asStateFlow()

    private val _stoppedByUser = MutableStateFlow(false)

    /**
     * O usuário encerrou a projeção ([stopByUser]). Enquanto vale, ninguém
     * reserva: nenhum protocolo volta sozinho até o usuário tocar num aparelho
     * ([chooseByUser], [resumeAfterStop]) ou o app recomeçar.
     */
    val stoppedByUser: StateFlow<Boolean> = _stoppedByUser.asStateFlow()

    /**
     * O protocolo que o usuário escolheu tocando na lista, ou `null`.
     *
     * Sem escolha, quem chega primeiro fica — e o celular no cabo da central
     * chega pelo AA ou pelo CarPlay nativos, que por isso têm a prioridade. Com
     * escolha, só o escolhido reserva até a escolha ser desfeita (cabo puxado,
     * toque em outro aparelho): o protocolo deixado de lado não volta sozinho
     * assim que o escolhido soltar a reserva por um instante.
     */
    private var userChoice: Owner? = null

    /**
     * Reserva para [who]. Devolve o token, ou `null` se outro protocolo tem a
     * reserva — ou se [othersActive] diz que o outro já está de pé por um caminho
     * que não passa por aqui (o AA sem fio, por exemplo).
     */
    @Synchronized
    fun tryAcquire(who: Owner, othersActive: () -> Boolean = { false }): Long? {
        if (_stoppedByUser.value) return null
        if (userChoice != null && userChoice != who) return null
        if (owner != null && owner != who) return null
        if (owner == null && othersActive()) return null
        owner = who
        return ++token
    }

    /** Solta a reserva se [reservation] ainda for a vigente. */
    @Synchronized
    fun release(reservation: Long) {
        if (reservation == token) owner = null
    }

    /** Quem cada protocolo chama para desmontar quando o usuário escolhe outro. */
    private val yieldHandlers = mutableMapOf<Owner, () -> Unit>()

    /**
     * Registra como [who] desmonta a pedido ([chooseByUser]); `null` desfaz.
     *
     * O desmonte é do dono: só ele sabe a ordem certa. O árbitro só avisa.
     */
    @Synchronized
    fun onYieldRequested(who: Owner, handler: (() -> Unit)?) {
        if (handler == null) yieldHandlers.remove(who) else yieldHandlers[who] = handler
    }

    /** Removes only this registration, without clearing a newer transport's handler. */
    @Synchronized
    fun clearYieldHandler(who: Owner, handler: () -> Unit) {
        if (yieldHandlers[who] === handler) yieldHandlers.remove(who)
    }

    /**
     * O usuário tocou num aparelho de [who]: daqui em diante só [who] reserva.
     *
     * Não tira a reserva de ninguém — quem a tem é avisado pelo que registrou em
     * [onYieldRequested], desmonta e solta. Devolve o dono atual quando é outro;
     * `null` quando o caminho já está livre (ou já é de [who]).
     */
    fun chooseByUser(who: Owner): Owner? {
        val (holder, handler) = synchronized(this) {
            _stoppedByUser.value = false
            userChoice = who
            val holder = owner?.takeIf { it != who }
            holder to holder?.let { yieldHandlers[it] }
        }
        // Fora da trava: o desmonte pode chamar release() daqui mesmo.
        handler?.invoke()
        return holder
    }

    /**
     * O usuário encerrou a projeção: quem a tem desmonta (pelo que registrou em
     * [onYieldRequested]) e ninguém reserva de novo até [resumeAfterStop] ou
     * [chooseByUser]. Devolve quem projetava.
     */
    /** Quem projetava quando o usuário encerrou (para saber que aparelho não é "novo"). */
    @Volatile var ownerAtUserStop: Owner? = null
        private set

    fun stopByUser(): Owner? {
        val (holder, handler) = synchronized(this) {
            // Com [beginUserStop] antes, o dono já foi guardado; depois do ByeBye ele pode ter saído.
            if (!_stoppedByUser.value) ownerAtUserStop = owner
            _stoppedByUser.value = true
            userChoice = null
            owner to owner?.let { yieldHandlers[it] }
        }
        handler?.invoke()
        return holder
    }

    /**
     * O "Encerrar" começou: trava já, antes do ByeBye ao celular. O desmonte em si vem em
     * [stopByUser], depois do ByeBye; nesse intervalo a sessão já ficava ociosa e o sem fio
     * automático escolhia o mesmo celular de novo (teste87, 09:02:14).
     */
    fun beginUserStop() {
        synchronized(this) {
            ownerAtUserStop = owner
            _stoppedByUser.value = true
            userChoice = null
        }
    }

    /** O usuário pediu um aparelho de novo: a projeção volta a poder começar. */
    @Synchronized
    fun resumeAfterStop() {
        _stoppedByUser.value = false
    }

    /** Desfaz a escolha do usuário, se ainda for [who]. */
    @Synchronized
    fun clearUserChoice(who: Owner) {
        if (userChoice == who) userChoice = null
    }

    @Synchronized
    fun userChoice(): Owner? = userChoice

    @Synchronized
    fun heldBy(): Owner? = owner

    /**
     * Por que [tryAcquire] recusaria [who] agora, para o log. Antes o log dizia só
     * "null holds the projection" — no carro em 15/10 a causa real era o
     * "Encerrar projeção", e não dava para saber.
     */
    @Synchronized
    fun refusalReason(who: Owner): String = when {
        _stoppedByUser.value -> "projeção encerrada pelo usuário"
        userChoice != null && userChoice != who -> "o usuário escolheu ${userChoice?.name}"
        owner != null && owner != who -> "${owner?.name} tem a projeção"
        else -> "outro protocolo ativo fora do árbitro"
    }

    @Synchronized
    fun isHeldBy(who: Owner): Boolean = owner == who

    /** Só para testes. */
    @Synchronized
    internal fun reset() {
        owner = null
        ownerAtUserStop = null
        userChoice = null
        _stoppedByUser.value = false
        yieldHandlers.clear()
    }
}
