package com.lpecom.gemglasses.bobai

import com.lpecom.gemglasses.bobai.data.BobAiController
import com.lpecom.gemglasses.bobai.data.JobSessionStore
import com.lpecom.gemglasses.bobai.domain.ApprovalStatus
import com.lpecom.gemglasses.bobai.domain.DocPage
import com.lpecom.gemglasses.bobai.domain.EquipmentResolver
import com.lpecom.gemglasses.bobai.domain.EvidenceAnswer
import com.lpecom.gemglasses.bobai.domain.JobStatus
import com.lpecom.gemglasses.bobai.domain.SourceDocument
import com.lpecom.gemglasses.bobai.office.OfficeJobRow
import com.lpecom.gemglasses.bobai.office.OfficeKnowledge
import com.lpecom.gemglasses.bobai.office.OfficeTaskRow
import com.lpecom.gemglasses.bobai.office.OfficeWork
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class BobAiControllerOfficeTest {
    @get:Rule val tmp = TemporaryFolder()

    private val t0 = 1_800_000_000_000L
    private var ids = 0
    private fun controller(clock: () -> Long = { t0 }) =
        BobAiController(JobSessionStore(File(tmp.root, "store.json")), now = clock, newId = { "id-${ids++}" })

    private fun knowledge(expiresAt: Long = t0 + 86_400_000L) = OfficeKnowledge(
        tenantId = "tenant-1", generatedAt = t0, expiresAt = expiresAt,
        documents = listOf(
            SourceDocument(
                id = "doc-zx9", tenantId = "tenant-1", title = "ZX-9 Service Manual", family = "ZX-9 Service Manual",
                revision = "C", applicableModels = setOf("ZX-9"), approvalStatus = ApprovalStatus.APPROVED,
                packId = "office-approved",
                pages = listOf(DocPage(1, "Opening the panel", "Turn the gas valve to OFF before opening the panel.")),
                isMock = false,
            ),
        ),
    )

    @Test fun `office documents become searchable for a confirmed model`() {
        val c = controller()
        c.applyOfficeKnowledge(knowledge())
        c.startOrResume()
        assertTrue(c.confirmEquipment("ZX-9", "SN1") is EquipmentResolver.Confirmation.Confirmed)
        val answer = c.knowledge.answer("how do I open the panel", c.activeSession()!!.equipment)
        answer as EvidenceAnswer.Answer
        val cite = answer.citations.single()
        assertEquals("doc-zx9", cite.documentId)
        assertEquals("C", cite.revision)
        assertEquals(1, cite.page)
        assertFalse(answer.stale)
    }

    @Test fun `office models become known`() {
        val c = controller()
        assertFalse(c.resolver.isKnownModel("ZX-9"))
        c.applyOfficeKnowledge(knowledge())
        assertTrue(c.resolver.isKnownModel("zx-9"))
        c.startOrResume()
        val r = c.confirmEquipment("ZX-9", "SN1") as EquipmentResolver.Confirmation.Confirmed
        assertEquals("tenant-1", r.equipment.tenantId)
        assertEquals("ZX-9 Service Manual", r.equipment.manufacturer)
    }

    private fun work(vararg ids: String) = OfficeWork(
        jobs = ids.map { OfficeJobRow(id = it, title = "Job $it", site = "Site $it", status = "open", revision = 1) },
        tasks = ids.map { OfficeTaskRow(id = "t-$it", jobId = it, title = "Task $it", completed = 1, revision = 1) },
    )

    @Test fun `office jobs replace previous office jobs and keep local sessions`() {
        val c = controller()
        c.applyOfficeKnowledge(knowledge())
        c.applyOfficeWork(work("a", "b"))
        c.startOrResume("office-b")
        c.applyOfficeWork(work("c"))
        val ids = c.state.value.jobs.map { it.id }
        assertFalse("office-a" in ids)
        assertTrue("office-b" in ids)   // has a live session
        assertTrue("office-c" in ids)
        assertFalse("job-mock-sample" in ids) // demo job hidden while paired
        val cJob = c.job("office-c")!!
        assertEquals("Site c", cJob.site)
        assertEquals("c", cJob.officeId)
        assertEquals(JobStatus.OPEN, cJob.status)
        assertEquals(listOf(true), cJob.tasks.map { it.done })
        c.endSession()
        c.applyOfficeWork(work("c"))
        assertNull(c.job("office-b"))
    }

    @Test fun `expired office knowledge is not readable`() {
        var clock = t0
        val c = controller { clock }
        c.applyOfficeKnowledge(knowledge(expiresAt = t0 + 1000))
        c.startOrResume()
        c.confirmEquipment("ZX-9", "SN1")
        clock = t0 + 2000
        val answer = c.knowledge.answer("how do I open the panel", c.activeSession()!!.equipment)
        assertTrue(answer !is EvidenceAnswer.Answer)
    }

    @Test fun `an office model written with a space is known and its manual applies`() {
        val c = controller()
        val base = knowledge()
        c.applyOfficeKnowledge(base.copy(documents = base.documents.map { it.copy(applicableModels = setOf("ZX 9")) }))
        assertTrue(c.resolver.isKnownModel("ZX 9"))
        c.startOrResume()
        assertTrue(c.confirmEquipment("ZX 9", "SN1") is EquipmentResolver.Confirmation.Confirmed)
        val answer = c.knowledge.answer("how do I open the panel", c.activeSession()!!.equipment)
        assertTrue(answer is EvidenceAnswer.Answer)
    }

    @Test fun `a manual left out of the next knowledge is no longer cited`() {
        val c = controller()
        val base = knowledge()
        val breaker = base.documents.single().copy(
            id = "doc-zx9-b", title = "ZX-9 Electrical", family = "ZX-9 Electrical",
            pages = listOf(DocPage(2, "Breaker", "Reset the breaker after replacing the fuse.")),
        )
        c.applyOfficeKnowledge(base.copy(documents = base.documents + breaker))
        c.startOrResume()
        c.confirmEquipment("ZX-9", "SN1")
        val eq = c.activeSession()!!.equipment
        assertEquals("doc-zx9", (c.knowledge.answer("how do I open the panel", eq) as EvidenceAnswer.Answer).citations.single().documentId)

        c.applyOfficeKnowledge(base.copy(documents = listOf(breaker)))
        assertEquals(EvidenceAnswer.NoEvidence, c.knowledge.answer("how do I open the panel", eq))
        assertNull(c.knowledge.document("doc-zx9"))
        assertEquals(listOf("doc-zx9-b"), c.state.value.packs.single { it.id == "office-approved" }.documentIds)
        assertTrue(c.knowledge.answer("how do I reset the breaker", eq) is EvidenceAnswer.Answer)
    }

    @Test fun `clearOffice forgets office manuals, models and jobs but keeps a job with a live session`() {
        val c = controller()
        c.applyOfficeKnowledge(knowledge())
        c.applyOfficeWork(work("a", "b"))
        c.startOrResume("office-b")
        c.clearOffice()
        assertFalse(c.resolver.isKnownModel("ZX-9"))
        assertTrue(c.knowledge.allDocuments().none { it.id == "doc-zx9" })
        assertTrue(c.state.value.packs.none { it.id == "office-approved" })
        assertNull(c.job("office-a"))
        assertTrue(c.job("office-b") != null)
        assertTrue(c.job("job-mock-sample") != null)
    }

    private val demoPacks = setOf("pack-abc", "pack-xyz", "pack-hvac-general", "pack-legacy")

    @Test fun `an unpaired phone shows the demo packs and manuals`() {
        val c = controller()
        assertFalse(c.officeActive())
        assertTrue(c.state.value.packs.map { it.id }.containsAll(demoPacks))
        assertTrue(c.knowledge.allDocuments().any { it.isMock })
        assertTrue(c.resolver.isKnownModel("XYZ-900"))
    }

    @Test fun `pairing hides the demo packs, manuals and models`() {
        val c = controller()
        c.applyOfficeKnowledge(knowledge())
        assertTrue(c.officeActive())
        assertEquals(listOf("office-approved"), c.state.value.packs.map { it.id })
        assertTrue(c.knowledge.allDocuments().none { it.isMock })
        assertFalse(c.resolver.isKnownModel("XYZ-900"))
        // A second sync keeps exactly one office pack and no demo packs.
        c.applyOfficeKnowledge(knowledge())
        assertEquals(listOf("office-approved"), c.state.value.packs.map { it.id })
    }

    @Test fun `Bob never answers from demo manuals on a paired phone`() {
        val c = controller()
        val base = knowledge()
        // The office also covers a demo model; only the office manual may be cited for it.
        c.applyOfficeKnowledge(base.copy(documents = base.documents.map { it.copy(applicableModels = setOf("ABC-123")) }))
        c.startOrResume()
        val r = c.confirmEquipment("ABC-123", "SN1") as EquipmentResolver.Confirmation.Confirmed
        assertEquals("tenant-1", r.equipment.tenantId)
        assertTrue(c.knowledge.applicableDocuments(r.equipment).all { it.id == "doc-zx9" })
        assertEquals(EvidenceAnswer.NoEvidence, c.knowledge.answer("igniter resistance ohms", r.equipment))
    }

    @Test fun `unpairing brings the demo packs back`() {
        val c = controller()
        c.applyOfficeKnowledge(knowledge())
        c.clearOffice()
        assertFalse(c.officeActive())
        assertEquals(demoPacks, c.state.value.packs.map { it.id }.toSet())
        assertTrue(c.knowledge.allDocuments().any { it.isMock })
        assertEquals(1, c.state.value.jobs.count { it.id == "job-mock-sample" })
    }

    @Test fun `pairing removes the demo job`() {
        val idle = controller()
        assertTrue(idle.job("job-mock-sample") != null)
        idle.applyOfficeKnowledge(knowledge())
        assertNull(idle.job("job-mock-sample"))
    }

    @Test fun `a demo job with a live session stays until that session ends`() {
        val busy = controller()
        busy.startOrResume("job-mock-sample")
        busy.applyOfficeKnowledge(knowledge())
        assertTrue(busy.job("job-mock-sample") != null)
        busy.endSession()
        busy.applyOfficeKnowledge(knowledge())
        assertNull(busy.job("job-mock-sample"))
    }

    @Test fun `demo procedures are offered on an unpaired phone`() {
        val unpaired = controller()
        unpaired.startOrResume()
        unpaired.confirmEquipment("ABC-123", "SN1")
        assertTrue(unpaired.procedureFor(unpaired.activeSession()) != null)
    }

    @Test fun `no demo procedure on a paired phone`() {
        val paired = controller()
        val base = knowledge()
        paired.applyOfficeKnowledge(base.copy(documents = base.documents.map { it.copy(applicableModels = setOf("ABC-123")) }))
        paired.startOrResume()
        paired.confirmEquipment("ABC-123", "SN1")
        assertNull(paired.procedureFor(paired.activeSession()))
        assertNull(paired.engine(paired.activeSession()))
    }
}
