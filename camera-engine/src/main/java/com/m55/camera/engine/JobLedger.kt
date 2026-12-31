package com.m55.camera.engine

/**
 * Serialises durable-job state between the single queue worker and user actions
 * (delete, retry). The worker's claim, its publish-or-fail tail, and each user action
 * run under one lock, so a delete can never remove pending rows that a running job is
 * still filling in, and a retry can never rewrite a manifest the worker owns.
 *
 * The lock is held only for short metadata work. Heavy processing runs outside it:
 * a delete that arrives mid-job is recorded and enforced when the worker finishes.
 */
class JobLedger {
    private val lock = Any()
    private var active: String? = null
    private val deleteRequested = HashSet<String>()

    /** Runs [block] with the ledger lock held. Use for scan-and-claim and user actions. */
    fun <T> exclusive(block: () -> T): T = synchronized(lock) { block() }

    /** Worker only: marks [jobId] as the job being processed. Call under [exclusive]. */
    fun begin(jobId: String) = synchronized(lock) {
        check(active == null) { "Job $active is still active" }
        active = jobId
    }

    fun isActive(jobId: String): Boolean = synchronized(lock) { active == jobId }

    /**
     * Call under [exclusive]. True means the job is idle and the caller may delete it now.
     * False means it is running: the delete is recorded and the worker will enforce it.
     */
    fun deleteNowOrDefer(jobId: String): Boolean = synchronized(lock) {
        if (active == jobId) {
            deleteRequested.add(jobId)
            false
        } else true
    }

    /**
     * Worker only: clears the active job and runs [tail] under the lock. [tail] receives
     * true when the user deleted the job while it ran. The active marker is cleared even
     * if [tail] throws.
     */
    fun <T> finish(jobId: String, tail: (userDeleted: Boolean) -> T): T = synchronized(lock) {
        check(active == jobId) { "Finishing $jobId but $active is active" }
        try {
            tail(deleteRequested.remove(jobId))
        } finally {
            active = null
        }
    }
}
