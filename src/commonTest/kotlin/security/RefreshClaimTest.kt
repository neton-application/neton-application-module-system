package security

import kotlinx.coroutines.*
import neton.core.config.getEnv
import neton.core.http.HttpException
import neton.core.http.NetonErrorCode
import neton.redis.*
import kotlin.test.*

class RefreshClaimTest {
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
