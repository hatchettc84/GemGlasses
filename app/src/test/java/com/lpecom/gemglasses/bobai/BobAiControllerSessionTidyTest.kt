package com.lpecom.gemglasses.bobai

import com.lpecom.gemglasses.bobai.data.BobAiController
import com.lpecom.gemglasses.bobai.data.JobSessionStore
import com.lpecom.gemglasses.bobai.data.UNASSIGNED_SITE
import com.lpecom.gemglasses.bobai.domain.JobStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class BobAiControllerSessionTidyTest {
    @get:Rule val tmp = TemporaryFolder()

    private var ids = 0
    private fun controller() =
        BobAiController(JobSessionStore(File(tmp.root, "store.json")), now = { 1_800_000_000_000L }, newId = { "id-${ids++}" })

    private fun walkUps(c: BobAiController) = c.state.value.jobs.filter { it.site == UNASSIGNED_SITE }

    @Test fun `ending a session takes its job out of in progress`() {
        val c = controller()
        val s = c.startOrResume()
        assertEquals(JobStatus.IN_PROGRESS, c.job(s.jobId)!!.status)
        c.endSession()
        assertEquals(JobStatus.OPEN, c.job(s.jobId)!!.status)
        assertNotNull(c.session(s.id)) // the summary screen still opens right after ending
    }

    @Test fun `on launch, ended walk-up sessions that recorded nothing are removed`() {
        val first = controller()
        repeat(3) { first.startOrResume(); first.confirmEquipment("ABC-123", "SN1"); first.endSession() }
        assertEquals(3, walkUps(first).size)

        val relaunched = controller()
        assertTrue(walkUps(relaunched).isEmpty())
        assertTrue(relaunched.state.value.sessions.isEmpty())
        assertNotNull(relaunched.job("job-mock-sample"))
    }

    @Test fun `on launch, walk-up sessions with notes or photos are kept`() {
        val first = controller()
        val noted = first.startOrResume().also { first.addNote("Flame sensor dirty"); first.endSession() }
        val photo = first.startOrResume().also { first.addCapture("captures/a.jpg", "phone"); first.endSession() }

        val relaunched = controller()
        assertNotNull(relaunched.session(noted.id))
        assertNotNull(relaunched.session(photo.id))
        assertTrue(walkUps(relaunched).all { it.status == JobStatus.OPEN })
    }

    @Test fun `on launch, the live session and its job are kept`() {
        val first = controller()
        val live = first.startOrResume()

        val relaunched = controller()
        assertEquals(live.id, relaunched.activeSession()?.id)
        assertEquals(JobStatus.IN_PROGRESS, relaunched.job(live.jobId)!!.status)
    }

    @Test fun `on launch, a reviewed walk-up job stays completed`() {
        val first = controller()
        val s = first.startOrResume()
        first.addNote("Replaced igniter")
        first.endSession()
        first.saveSummary(s.id, "Replaced igniter.", reviewed = true)

        val relaunched = controller()
        assertEquals(JobStatus.COMPLETED, relaunched.job(s.jobId)!!.status)
        assertNull(relaunched.activeSession())
    }
}
