package ru.arc.mounts

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import ru.arc.paper.api.ArcMetricGauge
import ru.arc.paper.api.ArcMetricsScope
import java.nio.file.Files
import java.util.UUID

class MountPurchaseJournalTest : StringSpec({
    "readers cannot change a published journal or invalidate its counts and locks" {
        val root = Files.createTempDirectory("arc-mount-journal-view-")
        try {
            val path = root.resolve("journal.json")
            val journal = FileMountPurchaseJournal(path)
            val first = journalRecord()
            val second = journalRecord()
            journal.persist(first) shouldBe true
            journal.persist(second) shouldBe true
            val snapshot = journal.records()
            shouldThrow<UnsupportedOperationException> { (snapshot as MutableList).clear() }
            journal.records() shouldBe listOf(first, second)
            journal.statusCounts.count(MountPurchaseJournalStatus.PREPARED) shouldBe 2
            val player = UUID.fromString(first.playerId)
            journal.hasOpenPurchase(player) shouldBe true

            val cancelled = first.copy(status = MountPurchaseJournalStatus.CANCELLED, updatedAt = 2L)
            journal.persist(cancelled) shouldBe true
            snapshot shouldBe listOf(first, second)
            journal.records() shouldBe listOf(second, cancelled)
            journal.statusCounts.unresolved shouldBe 1
            journal.hasOpenPurchase(player) shouldBe false
            FileMountPurchaseJournal(path).records() shouldBe journal.records()
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    "published purchase gauges match the durable records before and after updates and compaction" {
        val scope = mockk<ArcMetricsScope>()
        val readings = mutableMapOf<String, Double>()
        every { scope.gauge(any(), any(), any()) } answers {
            val name = thirdArg<Map<String, String>>()["status"] ?: firstArg<String>()
            object : ArcMetricGauge {
                override fun set(value: Double) { readings[name] = value }
                override fun value() = readings.getValue(name)
            }
        }
        val metrics = MountTechnicalMetrics(scope)
        fun check(journal: FileMountPurchaseJournal) {
            val records = journal.records()
            val counts = journal.statusCounts
            metrics.publish(true, true, 10, 4, counts)
            (counts === journal.statusCounts) shouldBe true
            val pending = records.count { !it.status.terminal || it.status == MountPurchaseJournalStatus.MANUAL_REVIEW }
            counts.unresolved shouldBe pending
            readings["arc_mount_purchase_journal_unresolved"] shouldBe pending.toDouble()
            for (status in MountPurchaseJournalStatus.entries) {
                val expected = records.count { it.status == status }
                counts.count(status) shouldBe expected
                readings[status.name.lowercase()] shouldBe expected.toDouble()
            }
        }
        val root = Files.createTempDirectory("arc-mount-journal-metrics-")
        try {
            val path = root.resolve("journal.json")
            val journal = FileMountPurchaseJournal(path)
            check(journal)
            val first = journalRecord()
            val second = journalRecord().copy(playerId = first.playerId)
            journal.persist(first) shouldBe true
            val previous = journal.statusCounts
            val review = first.withdrawalStarted().copy(status = MountPurchaseJournalStatus.MANUAL_REVIEW, updatedAt = 3L)
            journal.persist(first.withdrawalStarted()) shouldBe true
            journal.persist(review) shouldBe true
            journal.persist(second) shouldBe true
            check(journal)
            journal.statusCounts.unresolved shouldBe 2
            previous.count(MountPurchaseJournalStatus.PREPARED) shouldBe 1
            previous.unresolved shouldBe 1
            journal.persist(second.copy(status = MountPurchaseJournalStatus.CANCELLED, updatedAt = 2L)) shouldBe true
            check(journal)
            check(FileMountPurchaseJournal(path))

            val full = root.resolve("full.json")
            val records = List(4096) { index ->
                first.fundsWithdrawn().copy(
                    transactionId = UUID(1, index.toLong()).toString(),
                    status = if (index == 0) MountPurchaseJournalStatus.CANCELLED else MountPurchaseJournalStatus.COMPLETED,
                    updatedAt = 10L + index,
                )
            }
            Files.writeString(full, MountJson.gson.toJson(MountPurchaseJournalSnapshot(records = records)))
            val compacting = FileMountPurchaseJournal(full)
            check(compacting)
            compacting.statusCounts.count(MountPurchaseJournalStatus.CANCELLED) shouldBe 1
            compacting.persist(first) shouldBe true
            compacting.records().size shouldBe 4096
            compacting.statusCounts.count(MountPurchaseJournalStatus.CANCELLED) shouldBe 0
            check(compacting)
            check(FileMountPurchaseJournal(full))
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    "journal survives a process reload with exact evidence" {
        val path = Files.createTempDirectory("arc-mount-journal-reload-").resolve("journal.json")
        val journal = FileMountPurchaseJournal(path)
        val prepared = journalRecord()
        journal.persist(prepared) shouldBe true
        journal.persist(prepared.withdrawalStarted()) shouldBe true
        journal.persist(prepared.fundsWithdrawn()) shouldBe true

        val reloaded = FileMountPurchaseJournal(path)

        reloaded.records().single() shouldBe prepared.fundsWithdrawn()
        reloaded.hasOpenPurchase(UUID.fromString(prepared.playerId)) shouldBe true
    }

    "journal rejects illegal transitions and immutable identity changes" {
        val journal = FileMountPurchaseJournal(Files.createTempDirectory("arc-mount-journal-transition-").resolve("journal.json"))
        val prepared = journalRecord()
        journal.persist(prepared) shouldBe true

        shouldThrow<IllegalArgumentException> {
            journal.persist(prepared.copy(status = MountPurchaseJournalStatus.COMPLETED, updatedAt = 2L))
        }
        shouldThrow<IllegalArgumentException> {
            journal.persist(prepared.copy(priceMinor = prepared.priceMinor + 1L, updatedAt = 2L))
        }
    }

    "manual review remains an unresolved player lock" {
        val journal = FileMountPurchaseJournal(Files.createTempDirectory("arc-mount-journal-review-").resolve("journal.json"))
        val prepared = journalRecord()
        journal.persist(prepared) shouldBe true
        journal.persist(prepared.withdrawalStarted()) shouldBe true
        journal.persist(
            prepared.withdrawalStarted().copy(
                status = MountPurchaseJournalStatus.MANUAL_REVIEW,
                updatedAt = 3L,
                evidence = "ambiguous_withdrawal",
            ),
        ) shouldBe true

        journal.hasOpenPurchase(UUID.fromString(prepared.playerId)) shouldBe true
    }

    "manual review may advance only to a proven recovery state" {
        val journal = FileMountPurchaseJournal(Files.createTempDirectory("arc-mount-journal-recovery-").resolve("journal.json"))
        val prepared = journalRecord()
        val review =
            prepared.withdrawalStarted().copy(
                status = MountPurchaseJournalStatus.MANUAL_REVIEW,
                updatedAt = 3L,
                evidence = "provider_threw",
            )
        journal.persist(prepared) shouldBe true
        journal.persist(prepared.withdrawalStarted()) shouldBe true
        journal.persist(review) shouldBe true

        journal.persist(
            review.copy(
                status = MountPurchaseJournalStatus.FUNDS_WITHDRAWN,
                updatedAt = 4L,
                balanceAfterMinor = 5_000_000L,
                evidence = "history_withdrawal:91234",
            ),
        ) shouldBe true
        shouldThrow<IllegalArgumentException> {
            journal.persist(review.copy(status = MountPurchaseJournalStatus.CANCELLED, updatedAt = 5L))
        }
    }

    "old journal records without currency load as vault" {
        val path = Files.createTempDirectory("arc-mount-journal-legacy-").resolve("journal.json")
        Files.writeString(
            path,
            """{"schemaVersion":1,"records":[{"transactionId":"00000000-0000-0000-0000-000000000001","playerId":"00000000-0000-0000-0000-000000000002","mountId":"bee","kind":"LEVEL","target":"1","permission":"arc.mounts.bee.1","priceMinor":5000000,"status":"PREPARED","createdAt":1,"updatedAt":1}]}""",
        )

        FileMountPurchaseJournal(path).records().single().currency shouldBe "vault"
    }
})

private fun journalRecord() =
    MountPurchaseJournalRecord(
        transactionId = UUID.randomUUID().toString(),
        playerId = UUID.randomUUID().toString(),
        mountId = "bee",
        kind = MountPurchaseKind.LEVEL,
        target = "1",
        permission = "arc.mounts.bee.1",
        priceMinor = 5_000_000L,
        createdAt = 1L,
        updatedAt = 1L,
    )

private fun MountPurchaseJournalRecord.withdrawalStarted() =
    copy(
        status = MountPurchaseJournalStatus.WITHDRAWAL_STARTED,
        updatedAt = 2L,
        balanceBeforeMinor = 10_000_000L,
    )

private fun MountPurchaseJournalRecord.fundsWithdrawn() =
    withdrawalStarted().copy(
        status = MountPurchaseJournalStatus.FUNDS_WITHDRAWN,
        updatedAt = 3L,
        balanceAfterMinor = 5_000_000L,
        evidence = "exact_balance_delta",
    )
