package security

import kotlinx.coroutines.*
import neton.core.config.getEnv
import neton.core.http.HttpException
import neton.core.http.NetonErrorCode
import neton.redis.*
import kotlin.test.*
import kotlin.time.Clock

class RefreshClaimTest {
    @Test fun lateSentTouchCannotCrossRedisRevocationFence() = runBlocking {
        val port = getEnv("NETON_REFRESH_TEST_REDIS_PORT")?.toIntOrNull() ?: return@runBlocking
        val redis = DefaultRedisClient(RedisConfig(host = "127.0.0.1", port = port,
            keyPrefix = "touch-test:" + SessionRevocation.newId()))
        try {
            val authority = SessionRevocation(redis, 60)
            for (realm in listOf("admin", "account")) {
                val login = SessionRevocation.newId()
                val absolute = assertNotNull(authority.openSlidingSession(realm, login, 120))
                val key = "auth:session:revoked:$realm:$login"
                val baseline = Clock.System.now().toEpochMilliseconds() + 20_000
                redis.set(key, "idle:$baseline")
                authority.notifyAccountRevoked(realm, 42, 8)
                authority.notifyAccountRevoked(realm, 42, 7)
                assertNull(authority.touchIdle(realm, 42, 7, login, absolute, absolute))
                assertEquals("idle:$baseline", redis.getValue(key))

                val next = assertNotNull(authority.touchIdle(realm, 42, 8, login, absolute, absolute))
                assertTrue(next > baseline)
                authority.revokeSession(realm, login, 120)
                assertNull(authority.touchIdle(realm, 42, 8, login, absolute, absolute))
                assertEquals("1", redis.getValue(key))

                // Both missing and expired managed records fail closed.
                assertNull(authority.touchIdle(realm, 42, 8, "missing", absolute, absolute))
                redis.set(key, "idle:${baseline - 21_000}")
                assertNull(authority.touchIdle(realm, 42, 8, login, absolute, absolute))
            }
        } finally {
            redis.close()
        }
    }

    @Test fun missingStoreCannotAuthorizeRefresh() = runBlocking {
        val failure = assertFailsWith<HttpException> {
            SessionRevocation(null).claimRefresh("admin", "original", 60, 100)
        }
        assertEquals(NetonErrorCode.SERVICE_UNAVAILABLE, failure.code)
    }

    @Test fun twoClaimantsAtConsumptionBoundary() = runBlocking {
        val port = getEnv("NETON_REFRESH_TEST_REDIS_PORT")?.toIntOrNull() ?: return@runBlocking
        val redis = DefaultRedisClient(RedisConfig(host = "127.0.0.1", port = port,
            keyPrefix = "refresh-test:" + SessionRevocation.newId()))
        try {
            for (realm in listOf("admin", "account")) {
                val bothReady = CompletableDeferred<Unit>()
                var arrived = 0
                val gate = object : RedisClient by redis {
                    override suspend fun evalToLong(script: String, keys: List<String>, args: List<String>): Long? {
                        if (++arrived == 2) bothReady.complete(Unit)
                        bothReady.await()
                        return redis.evalToLong(script, keys, args)
                    }
                }
                val revocation = SessionRevocation(gate)
                val results = withTimeout(5000) {
                    List(2) { async {
                        try {
                            assertEquals(SessionRevocation.RefreshUse.FIRST,
                                revocation.claimRefresh(realm, "original", 60, 100))
                            true
                        } catch (e: HttpException) {
                            assertEquals(NetonErrorCode.OPERATION_CONFLICT, e.code)
                            false
                        }
                    } }.awaitAll()
                }
                assertEquals(1, results.count { it })
            }
        } finally {
            redis.close()
        }
    }
}
