package dev.zerotermux.plugins.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginTaskSchedulerTest {
    private val jobId = 10_000
    private val job = PluginTaskJob("dev.example.plugin", "backup", 900_000L, persisted = true)

    @Test
    fun `an unchanged pending job keeps its schedule`() {
        val scheduler = FakeScheduler(mapOf(jobId to job))

        scheduler.scheduleIfChanged(jobId, job)

        assertTrue(scheduler.scheduled.isEmpty())
    }

    @Test
    fun `a missing job is scheduled once on repeated reconciles`() {
        val scheduler = FakeScheduler()

        repeat(2) { scheduler.scheduleIfChanged(jobId, job) }

        assertEquals(listOf(jobId to job), scheduler.scheduled)
    }

    @Test
    fun `a changed interval replaces the pending job in its slot`() {
        val scheduler = FakeScheduler(mapOf(jobId to job.copy(intervalMs = 1_800_000L)))

        scheduler.scheduleIfChanged(jobId, job)

        assertEquals(listOf(jobId to job), scheduler.scheduled)
    }

    @Test
    fun `a pending job for another plugin or task is replaced`() {
        val otherJobs = listOf(
            job.copy(pluginId = "dev.example.other"),
            job.copy(taskId = "sync"),
        )
        for (otherJob in otherJobs) {
            val scheduler = FakeScheduler(mapOf(jobId to otherJob))

            scheduler.scheduleIfChanged(jobId, job)

            assertEquals(listOf(jobId to job), scheduler.scheduled)
        }
    }

    @Test
    fun `a legacy non-persisted job is upgraded once`() {
        val scheduler = FakeScheduler(mapOf(jobId to job.copy(persisted = false)))

        repeat(2) { scheduler.scheduleIfChanged(jobId, job) }

        assertEquals(listOf(jobId to job), scheduler.scheduled)
    }

    private class FakeScheduler(pending: Map<Int, PluginTaskJob> = emptyMap()) : PluginTaskScheduler {
        private val pendingJobs = pending.toMutableMap()
        val scheduled = mutableListOf<Pair<Int, PluginTaskJob>>()

        override fun getPendingJob(jobId: Int): PluginTaskJob? = pendingJobs[jobId]

        override fun schedule(jobId: Int, job: PluginTaskJob) {
            scheduled += jobId to job
            pendingJobs[jobId] = job
        }

        override fun cancel(jobId: Int) {
            pendingJobs.remove(jobId)
        }
    }
}
