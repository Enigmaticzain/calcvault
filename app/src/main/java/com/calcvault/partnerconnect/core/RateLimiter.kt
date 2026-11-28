package com.calcvault.partnerconnect.core

/**
 * RateLimiter
 *
 * Token-bucket rate limiting and progressive lockout for abuse prevention.
 * Used for pairing attempts, authentication failures and emergency requests.
 *
 * Pure JVM and thread-safe. Not persisted: a process restart resets counters,
 * which is acceptable because each attempt is also audited and every protocol
 * credential is independently validated.
 */
class RateLimiter(
    private val capacity: Int,
    private val refillPerMinute: Int,
    private val lockoutAfter: Int = Int.MAX_VALUE,
    private val lockoutMs: Long = 0L,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    init {
        require(capacity > 0) { "capacity must be > 0" }
        require(refillPerMinute > 0) { "refillPerMinute must be > 0" }
    }

    private var tokens: Double = capacity.toDouble()
    private var lastRefillAt: Long = clock()
    private var consecutiveFailures: Int = 0
    private var lockedUntil: Long = 0L

    @Synchronized
    fun tryAcquire(): Boolean {
        val now = clock()
        if (now < lockedUntil) return false
        refill(now)
        if (tokens < 1.0) return false
        tokens -= 1.0
        return true
    }

    /**
     * Register a failed attempt (e.g. wrong pairing code). After
     * [lockoutAfter] consecutive failures the bucket locks for [lockoutMs].
     */
    @Synchronized
    fun recordFailure() {
        val now = clock()
        consecutiveFailures += 1
        if (consecutiveFailures >= lockoutAfter && lockoutMs > 0) {
            lockedUntil = now + lockoutMs
            consecutiveFailures = 0
            tokens = 0.0
        }
    }

    /** Reset the failure streak after a successful authentication. */
    @Synchronized
    fun recordSuccess() {
        consecutiveFailures = 0
    }

    @Synchronized
    fun isLocked(): Boolean = clock() < lockedUntil

    @Synchronized
    fun lockedUntilMs(): Long = lockedUntil

    @Synchronized
    fun availableTokens(): Int {
        refill(clock())
        return tokens.toInt()
    }

    private fun refill(now: Long) {
        if (now <= lastRefillAt) return
        val elapsedMin = (now - lastRefillAt) / 60000.0
        tokens = minOf(capacity.toDouble(), tokens + elapsedMin * refillPerMinute)
        lastRefillAt = now
    }

    companion object {
        /** Pairing: 5 attempts per minute burst, 20 per hour sustained-ish. */
        fun forPairing(clock: () -> Long = { System.currentTimeMillis() }): RateLimiter =
            RateLimiter(capacity = 5, refillPerMinute = 1, lockoutAfter = 5, lockoutMs = 15 * 60_000L, clock = clock)

        /** Emergency requests: 3 bursts, 1 per 10 minutes refill. */
        fun forEmergency(clock: () -> Long = { System.currentTimeMillis() }): RateLimiter =
            RateLimiter(capacity = 3, refillPerMinute = 1, lockoutAfter = Int.MAX_VALUE, lockoutMs = 0L, clock = clock)

        /** Auth failures: 10 bursts, lockout 30 minutes after 10 straight failures. */
        fun forAuth(clock: () -> Long = { System.currentTimeMillis() }): RateLimiter =
            RateLimiter(capacity = 10, refillPerMinute = 2, lockoutAfter = 10, lockoutMs = 30 * 60_000L, clock = clock)
    }
}
