package com.leaplink.app.transport.usb.carplay

import com.leaplink.app.transport.usb.carplay.CarPlayHandshake.Stage
import org.junit.Assert.*
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * O coordenador da fase 6: o que se prova aqui é **ordem e ciclo de vida**, que é
 * onde os defeitos de campo moram. A pilha real é USB e não entra num teste de JVM;
 * o dublê abaixo registra cada chamada na sequência em que ela aconteceu.
 */
class CarPlaySessionCoordinatorTest {

    private class FakeStack : CarPlayWiredStack {
        var consent = true
        var androidAuto = false
        var bringUpError: Throwable? = null
        var attachError: Throwable? = null
        var controlError: Throwable? = null
        var reachProjecting = false
        var port = 7001
        var bringUpGate: CountDownLatch? = null
        var onControl: (() -> Unit)? = null
        var onAttach: (() -> Unit)? = null
        var onControlMedia: (((CarPlayMediaProgress) -> Unit) -> Unit)? = null
        var closeGate: CountDownLatch? = null
        val calls = Collections.synchronizedList(mutableListOf<String>())
        val sessions = Collections.synchronizedList(mutableListOf<FakeSession>())
        var observedCancel = false

        override fun hasVpnConsent(): Boolean {
            calls += "hasVpnConsent"
            return consent
        }

        override fun isAndroidAutoActive(): Boolean {
            calls += "isAndroidAutoActive"
            return androidAuto
        }

        override fun bringUp(
            isCancelled: () -> Boolean,
            onStage: (Stage, String?) -> Unit,
        ): CarPlayWiredStack.Session {
            calls += "bringUp"
            onStage(Stage.USBMUX_CLAIMED, "config=6")
            bringUpGate?.await(3, TimeUnit.SECONDS)
            observedCancel = isCancelled()
            bringUpError?.let { throw it }
            onStage(Stage.LOCKDOWN_PAIRED, null)
            onStage(Stage.NCM_LINK_UP, null)
            return FakeSession().also { sessions += it }
        }

        inner class FakeSession : CarPlayWiredStack.Session {
            var closes = 0

            override fun attachAirPlay(linkLocal: String): Int {
                calls += "attachAirPlay($linkLocal)"
                attachError?.let { throw it }
                onAttach?.invoke()
                return port
            }

            override fun runControl(
                linkLocal: String,
                airPlayPort: Int,
                onStage: (Stage, String?) -> Unit,
                onMedia: (CarPlayMediaProgress) -> Unit,
            ) {
                calls += "runControl($airPlayPort)"
                onStage(Stage.IAP2_IDENTIFIED, null)
                onStage(Stage.CARPLAY_START_SENT, "port=$airPlayPort")
                if (reachProjecting) onStage(Stage.VIDEO_FIRST_FRAME, null)
                onControlMedia?.invoke(onMedia)
                controlError?.let { throw it }
                onControl?.invoke()
            }

            @Volatile var closingThread: Thread? = null

            override fun close() {
                closingThread = Thread.currentThread()
                synchronized(this) { closes++ }
                calls += "close"
                closeGate?.await(3, TimeUnit.SECONDS)
            }
        }
    }

    private val direct = Executor { it.run() }
    private val states = Collections.synchronizedList(mutableListOf<CarPlaySessionState>())
    private val stages = Collections.synchronizedList(mutableListOf<String>())
    private val stack = FakeStack()

    private fun coordinator(executor: Executor = direct) = CarPlaySessionCoordinator(
        stack = stack,
        onState = states::add,
        newRecorder = {
            CarPlayHandshake.Recorder(clock = { 0L }, sink = { _, line -> stages += line })
        },
        executor = executor,
    )

    @Test fun theHappyPathAssemblesInOrderAndTearsDownOnce() {
        val coordinator = coordinator()
        assertTrue(coordinator.start())

        assertEquals(
            listOf(
                "isAndroidAutoActive", "hasVpnConsent", "bringUp",
                "attachAirPlay(fe80::2)", "runControl(7001)", "close",
            ),
            stack.calls.toList(),
        )
        assertEquals(
            listOf(
                CarPlaySessionState.Starting,
                CarPlaySessionState.Active(7001),
                CarPlaySessionState.Stopped,
            ),
            states.toList(),
        )
        assertEquals(1, stack.sessions.single().closes)
        assertFalse(coordinator.isRunning)
    }

    /** A porta real é a do listener, não a 7000 presumida — ela tem de chegar ao 0x4301. */
    @Test fun theAnnouncedPortIsTheOneTheListenerActuallyGot() {
        stack.port = 54321
        coordinator().start()
        assertTrue(stack.calls.contains("runControl(54321)"))
        assertEquals(CarPlaySessionState.Active(54321), states.first { it is CarPlaySessionState.Active })
        assertTrue(stages.any { it.contains("CARPLAY_START_SENT") && it.contains("port=54321") })
    }

    /** Perguntar antes de reenumerar: um bloqueio não pode custar uma reenumeração. */
    @Test fun androidAutoBlocksBeforeTheCableIsTouched() {
        stack.androidAuto = true
        assertFalse(coordinator().start())
        assertEquals(listOf("isAndroidAutoActive"), stack.calls.toList())
        assertEquals(
            listOf(CarPlaySessionState.Blocked(CarPlaySessionCoordinator.BLOCKED_ANDROID_AUTO)),
            states.toList(),
        )
    }

    @Test fun missingVpnConsentAsksForItInsteadOfFailingHalfwayThrough() {
        stack.consent = false
        assertFalse(coordinator().start())
        assertEquals(listOf("isAndroidAutoActive", "hasVpnConsent"), stack.calls.toList())
        assertEquals(listOf(CarPlaySessionState.AwaitingVpnConsent), states.toList())
    }

    @Test fun bringUpFailureReportsTheStageItReachedAndOnlyTheClass() {
        stack.bringUpError = IllegalStateException("iPhone recusou o par com a mensagem secreta")
        coordinator().start()

        val failure = states.last() as CarPlaySessionState.Failed
        assertEquals(Stage.USBMUX_CLAIMED, failure.stage)
        assertEquals("IllegalStateException", failure.failureClass)
        assertFalse(states.toString().contains("mensagem secreta"))
        assertTrue(stack.sessions.isEmpty())
    }

    @Test fun aFailureAfterTheLinkIsUpStillClosesTheLink() {
        stack.attachError = java.io.IOException("VPN sem consentimento")
        coordinator().start()

        val failure = states.last() as CarPlaySessionState.Failed
        // O último degrau vencido foi o NCM: é ele que diz onde parou.
        assertEquals(Stage.NCM_LINK_UP, failure.stage)
        assertEquals("IOException", failure.failureClass)
        assertEquals(1, stack.sessions.single().closes)
        assertFalse(stack.calls.contains("runControl(7001)"))
    }

    /**
     * F03: o transporte caiu com o iAP2 vivo. A pilha encerra o controle lançando a
     * causa, e o coordenador sai de Active para Failed — nunca fica "ativo" sem túnel.
     */
    @Test fun aLostTransportAfterActiveEndsAsFailedWithItsClass() {
        stack.controlError = CarPlayTransportLostException("VPN caiu")
        coordinator().start()

        assertTrue(states.contains(CarPlaySessionState.Active(7001)))
        val failure = states.last() as CarPlaySessionState.Failed
        assertEquals(Stage.CARPLAY_START_SENT, failure.stage)
        assertEquals("CarPlayTransportLostException", failure.failureClass)
        assertEquals(1, stack.sessions.single().closes)
    }

    /** Cabo removido no meio não é defeito: é fim de sessão. */
    @Test fun stoppingDuringTheSessionEndsAsStoppedNotFailed() {
        val coordinator = coordinator()
        stack.onControl = { coordinator.stop() }
        coordinator.start()

        assertTrue(states.contains(CarPlaySessionState.Active(7001)))
        assertEquals(CarPlaySessionState.Stopped, states.last())
        assertFalse(states.any { it is CarPlaySessionState.Failed })
    }

    @Test fun stoppingWhileStartingLeavesStoppedNotStarting() {
        val gate = CountDownLatch(1)
        stack.bringUpGate = gate
        val coordinator = coordinator(Executors.newSingleThreadExecutor())
        assertTrue(coordinator.start())
        // A montagem está presa dentro do bringUp; o usuário desliga agora.
        coordinator.stop()
        gate.countDown()

        val deadline = System.currentTimeMillis() + 3_000
        while (coordinator.isRunning && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertFalse("o worker não terminou", coordinator.isRunning)
        assertEquals(CarPlaySessionState.Stopped, states.last())
        assertTrue("o bringUp tem de ver o cancelamento", stack.observedCancel)
        // A sessão que nasceu órfã foi fechada, e nada depois dela foi publicado.
        assertEquals(1, stack.sessions.single().closes)
        assertFalse(stack.calls.contains("attachAirPlay(fe80::2)"))
    }

    /** O 0x52 reenumera o iPhone: o aparelho que volta não pode abrir uma segunda sessão. */
    @Test fun onlyOneSessionAtATime() {
        val gate = CountDownLatch(1)
        stack.bringUpGate = gate
        val coordinator = coordinator(Executors.newSingleThreadExecutor())
        assertTrue(coordinator.start())
        assertFalse("a segunda chamada tem de ser recusada", coordinator.start())
        gate.countDown()

        val deadline = System.currentTimeMillis() + 3_000
        while (coordinator.isRunning && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertEquals(1, stack.sessions.size)
    }

    /**
     * F05: um start() repetido com a sessão viva não pode publicar nada por cima dela —
     * nem mesmo se a pré-condição mudou entretanto.
     */
    @Test fun aSecondStartDuringActiveDoesNotPublishOverTheLiveSession() {
        lateinit var coordinator: CarPlaySessionCoordinator
        var second: Boolean? = null
        stack.onControl = {
            stack.consent = false
            stack.androidAuto = true
            second = coordinator.start()
        }
        coordinator = coordinator()
        coordinator.start()

        assertEquals(false, second)
        assertFalse(states.any { it is CarPlaySessionState.Blocked || it is CarPlaySessionState.AwaitingVpnConsent })
    }

    /** F05: um stop() entre o attach e o runControl não deixa o 0x4301 sair. */
    @Test fun aStopBetweenAttachAndControlNeverStartsTheControl() {
        lateinit var coordinator: CarPlaySessionCoordinator
        stack.onAttach = { coordinator.stop() }
        coordinator = coordinator()
        coordinator.start()

        assertFalse(stack.calls.any { it.startsWith("runControl") })
        assertEquals(CarPlaySessionState.Stopped, states.last())
        assertEquals(1, stack.sessions.single().closes)
    }

    /**
     * F04: stop() e o fim do worker disputam o fechamento. Fecha uma vez só, longe da
     * thread de quem chamou o stop(), e o worker espera esse fechamento terminar antes
     * de liberar a próxima sessão.
     */
    @Test fun stopClosesOnceOffTheCallerThreadAndTheWorkerWaitsForIt() {
        val closeGate = CountDownLatch(1)
        val inControl = CountDownLatch(1)
        val release = CountDownLatch(1)
        stack.onControl = {
            inControl.countDown()
            release.await(3, TimeUnit.SECONDS)
        }
        val coordinator = coordinator(Executors.newSingleThreadExecutor())
        coordinator.start()
        assertTrue(inControl.await(3, TimeUnit.SECONDS))

        stack.closeGate = closeGate
        val caller = Thread.currentThread()
        val started = System.nanoTime()
        coordinator.stop()
        val stopMillis = (System.nanoTime() - started) / 1_000_000
        assertTrue("stop() bloqueou ${stopMillis}ms", stopMillis < 500)
        assertEquals(CarPlaySessionState.Stopped, states.last())

        release.countDown() // o controle volta; o worker vai ao finally
        Thread.sleep(100)
        assertTrue("o worker não pode liberar antes de o fechamento terminar", coordinator.isRunning)
        closeGate.countDown()

        val deadline = System.currentTimeMillis() + 3_000
        while (coordinator.isRunning && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertFalse(coordinator.isRunning)
        val session = stack.sessions.single()
        assertEquals(1, session.closes)
        assertNotSame(caller, session.closingThread)
    }

    /** A mídia avança e volta, e cada passo vira um Active com o progresso — sem regredir o controle. */
    @Test fun mediaProgressIsPublishedInBothDirections() {
        stack.onControlMedia = { onMedia ->
            onMedia(CarPlayMediaProgress.AIRPLAY_PAIRED)
            onMedia(CarPlayMediaProgress.MEDIA_NEGOTIATED)
            onMedia(CarPlayMediaProgress.PROJECTING)
            onMedia(CarPlayMediaProgress.PROJECTING) // repetido não republica
            onMedia(CarPlayMediaProgress.CONTROL_ONLY)
        }
        coordinator().start()

        assertEquals(
            listOf(
                CarPlaySessionState.Starting,
                CarPlaySessionState.Active(7001),
                CarPlaySessionState.Active(7001, CarPlayMediaProgress.AIRPLAY_PAIRED),
                CarPlaySessionState.Active(7001, CarPlayMediaProgress.MEDIA_NEGOTIATED),
                CarPlaySessionState.Active(7001, CarPlayMediaProgress.PROJECTING),
                CarPlaySessionState.Active(7001, CarPlayMediaProgress.CONTROL_ONLY),
                CarPlaySessionState.Stopped,
            ),
            states.toList(),
        )
    }

    @Test fun stopIsIdempotentAndSafeBeforeAnyStart() {
        val coordinator = coordinator()
        coordinator.stop()
        coordinator.stop()
        assertEquals(CarPlaySessionState.Idle, coordinator.state)
        assertTrue(states.isEmpty())
    }

    @Test fun everyStageReachesTheTelemetryWithTheProbeShape() {
        coordinator().start()
        assertTrue(stages.any { it.startsWith("USBMUX_CLAIMED OK") })
        assertTrue(stages.any { it.startsWith("LOCKDOWN_PAIRED OK") })
        assertTrue(stages.any { it.startsWith("NCM_LINK_UP OK") })
        assertTrue(stages.any { it.startsWith("IAP2_IDENTIFIED OK") })
        assertTrue(stages.any { it.startsWith("CARPLAY_START_SENT OK") })
    }
}
