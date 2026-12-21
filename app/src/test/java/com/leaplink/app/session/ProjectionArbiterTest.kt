package com.leaplink.app.session

import com.leaplink.app.session.ProjectionArbiter.Owner
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProjectionArbiterTest {

    @After fun reset() = ProjectionArbiter.reset()

    @Test fun `without a user choice the first to arrive keeps the projection`() {
        val aa = ProjectionArbiter.tryAcquire(Owner.ANDROID_AUTO)
        assertNotNull(aa)
        assertNull(ProjectionArbiter.tryAcquire(Owner.CARLINKIT))
        assertNull(ProjectionArbiter.tryAcquire(Owner.CARPLAY))
        ProjectionArbiter.release(aa!!)
        assertNotNull(ProjectionArbiter.tryAcquire(Owner.CARLINKIT))
    }

    @Test fun `choosing the dongle names who has to stop and does not steal the reservation`() {
        val aa = ProjectionArbiter.tryAcquire(Owner.ANDROID_AUTO)!!
        assertEquals(Owner.ANDROID_AUTO, ProjectionArbiter.chooseByUser(Owner.CARLINKIT))
        // Quem tem a reserva desmonta e solta; até lá, ninguém entra por cima.
        assertEquals(Owner.ANDROID_AUTO, ProjectionArbiter.heldBy())
        assertNull(ProjectionArbiter.tryAcquire(Owner.CARLINKIT))
        ProjectionArbiter.release(aa)
        assertNotNull(ProjectionArbiter.tryAcquire(Owner.CARLINKIT))
    }

    @Test fun `the protocol set aside does not come back on its own`() {
        ProjectionArbiter.chooseByUser(Owner.CARLINKIT)
        // O dongle soltou por um instante (reconexão): o AA nativo, com o
        // celular ainda no cabo da central, não pode tomar o lugar.
        assertNull(ProjectionArbiter.tryAcquire(Owner.ANDROID_AUTO))
        assertNull(ProjectionArbiter.tryAcquire(Owner.CARPLAY))
        assertNotNull(ProjectionArbiter.tryAcquire(Owner.CARLINKIT))
    }

    @Test fun `clearing the choice gives priority back to whoever arrives`() {
        ProjectionArbiter.chooseByUser(Owner.CARLINKIT)
        ProjectionArbiter.clearUserChoice(Owner.CARLINKIT)
        assertNull(ProjectionArbiter.userChoice())
        assertNotNull(ProjectionArbiter.tryAcquire(Owner.ANDROID_AUTO))
    }

    @Test fun `a stale clear does not undo a newer choice`() {
        ProjectionArbiter.chooseByUser(Owner.CARLINKIT)
        ProjectionArbiter.chooseByUser(Owner.ANDROID_AUTO)
        ProjectionArbiter.clearUserChoice(Owner.CARLINKIT)
        assertEquals(Owner.ANDROID_AUTO, ProjectionArbiter.userChoice())
    }

    @Test fun `choosing another protocol asks the holder to yield`() {
        val aa = ProjectionArbiter.tryAcquire(Owner.ANDROID_AUTO)!!
        var yielded = 0
        ProjectionArbiter.onYieldRequested(Owner.ANDROID_AUTO) {
            yielded++
            // O desmonte pode soltar a reserva de dentro do aviso.
            ProjectionArbiter.release(aa)
        }
        ProjectionArbiter.chooseByUser(Owner.CARLINKIT)
        assertEquals(1, yielded)
        assertNotNull(ProjectionArbiter.tryAcquire(Owner.CARLINKIT))
    }

    @Test fun `nobody is asked to yield when the path is free or already ours`() {
        var yielded = 0
        ProjectionArbiter.onYieldRequested(Owner.CARLINKIT) { yielded++ }
        ProjectionArbiter.chooseByUser(Owner.CARLINKIT)
        ProjectionArbiter.tryAcquire(Owner.CARLINKIT)
        ProjectionArbiter.chooseByUser(Owner.CARLINKIT)
        assertEquals(0, yielded)
    }

    @Test fun `choosing the current owner names nobody to stop`() {
        ProjectionArbiter.tryAcquire(Owner.CARLINKIT)
        assertNull(ProjectionArbiter.chooseByUser(Owner.CARLINKIT))
    }

    @Test fun `ending the projection stops the owner and nobody comes back on its own`() {
        var yielded = 0
        ProjectionArbiter.onYieldRequested(Owner.ANDROID_AUTO) { yielded++ }
        val aa = ProjectionArbiter.tryAcquire(Owner.ANDROID_AUTO)!!
        assertEquals(Owner.ANDROID_AUTO, ProjectionArbiter.holder.value)
        assertEquals(Owner.ANDROID_AUTO, ProjectionArbiter.stopByUser())
        assertEquals(1, yielded)
        assertTrue(ProjectionArbiter.stoppedByUser.value)
        ProjectionArbiter.release(aa)
        assertNull(ProjectionArbiter.holder.value)
        // Celular ainda no cabo, dongle ainda plugado: ninguém reserva sozinho.
        assertNull(ProjectionArbiter.tryAcquire(Owner.ANDROID_AUTO))
        assertNull(ProjectionArbiter.tryAcquire(Owner.CARPLAY))
        assertNull(ProjectionArbiter.tryAcquire(Owner.CARLINKIT))
    }

    @Test fun `a tap on a device lifts the stop`() {
        ProjectionArbiter.stopByUser()
        ProjectionArbiter.resumeAfterStop()
        assertFalse(ProjectionArbiter.stoppedByUser.value)
        assertNotNull(ProjectionArbiter.tryAcquire(Owner.ANDROID_AUTO))
    }

    @Test fun `choosing the dongle after a stop lifts it too`() {
        ProjectionArbiter.stopByUser()
        ProjectionArbiter.chooseByUser(Owner.CARLINKIT)
        assertFalse(ProjectionArbiter.stoppedByUser.value)
        assertNotNull(ProjectionArbiter.tryAcquire(Owner.CARLINKIT))
    }

    @Test fun `the refusal says why and the stop remembers who was projecting`() {
        val carPlay = ProjectionArbiter.tryAcquire(ProjectionArbiter.Owner.CARPLAY)!!
        assertEquals("CARPLAY tem a projeção", ProjectionArbiter.refusalReason(ProjectionArbiter.Owner.ANDROID_AUTO))
        ProjectionArbiter.stopByUser()
        ProjectionArbiter.release(carPlay)
        assertEquals(ProjectionArbiter.Owner.CARPLAY, ProjectionArbiter.ownerAtUserStop)
        assertEquals("projeção encerrada pelo usuário", ProjectionArbiter.refusalReason(ProjectionArbiter.Owner.ANDROID_AUTO))
    }
}
