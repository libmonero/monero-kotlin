package monero

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.io.IOException
import java.time.Duration
import kotlin.test.assertTrue
import monero.common.MoneroError
import monero.common.MoneroJson

/**
 * The monero-lws of the integration tests: the probe that waits for it to answer, the post it takes and the wait for
 * the scan of an account, which the light wallet tests share. The server is the one of the compose of
 * src/test/integration, at the URI of the environment variable MONERO_KOTLIN_TEST_LWS_URI or at
 * http://127.0.0.1:8443.
 */
object LwsSupport {

    val lwsUri = System.getenv("MONERO_KOTLIN_TEST_LWS_URI") ?: "http://127.0.0.1:8443"

    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()

    // the rest server takes a while to come up after the compose starts it, so the probe of a server that the
    // environment names retries for a minute before it skips, since the workflow that names it is the one that boots
    // it. the default uri gets three tries: a server that is not answering it in the workflow without one is not
    // coming, and the minute would only hold the classes behind these tests back. a server that answers but is not
    // an lws fails the probe, since the version of an lws names its server type. the probe waits only while the
    // server refuses the connection, or answers before monero-lws is ready
    val isUp: Boolean by lazy {
        val tries = if (System.getenv("MONERO_KOTLIN_TEST_LWS_URI") != null) 60 else 3
        (1..tries).any {
            try {
                val version = post("/get_version", "{}")
                assertTrue(
                    version.contains("\"server_type\":\"monero-lws\""),
                    "the server at $lwsUri is not a monero-lws: $version"
                )
                true
            } catch (_: IOException) {
                Thread.sleep(1000)
                false
            } catch (_: MoneroError) {
                // the rest server answers before monero-lws is ready, so a request it refuses is
                // the server not being up yet
                Thread.sleep(1000)
                false
            }
        }
    }

    /**
     * Post a body to a path of the server.
     *
     * @param path is the path of the request
     * @param body is the body of the request
     * @return the body of the answer
     * @throws MoneroError if the server answers anything but 200
     */
    fun post(path: String, body: String): String {
        val request = HttpRequest.newBuilder(URI.create(lwsUri + path))
            .header("Content-Type", "application/json")
            .timeout(Duration.ofSeconds(30))
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        if (response.statusCode() != 200) throw MoneroError(
            "POST $path answered ${response.statusCode()}: ${response.body()}"
        )
        return response.body()
    }

    /**
     * Wait for the scan of an account to reach the height of the chain: the server sees the new blocks over zmq
     * and scans them in the background.
     *
     * @param address is the address of the account
     * @param viewKey is the private view key of the account
     * @param timeout is how long the scan has to reach the height of the chain, which a scanner that serves the
     * accounts of the other tests can need more than the minute of the default
     * @throws MoneroError if the scan does not reach the height of the chain in the timeout
     */
    fun waitScannedToChain(address: String, viewKey: String, timeout: Duration = Duration.ofMinutes(1)) {
        waitScanned(address, viewKey, null, timeout)
    }

    /**
     * Wait for the scan of an account to reach a height.
     *
     * @param address is the address of the account
     * @param viewKey is the private view key of the account
     * @param height is the block height the account has to reach, or null for the height of the chain
     * @param timeout is how long the scan has to reach the height
     * @throws MoneroError if the scan does not reach the height in the timeout
     */
    fun waitScanned(address: String, viewKey: String, height: Long? = null, timeout: Duration = Duration.ofMinutes(1)) {
        // a height below zero matches the answer of a missing field, which would read as one that was reached
        require(height == null || height >= 0) { "the height to wait for cannot be negative: $height" }
        val deadline = System.nanoTime() + timeout.toNanos()

        // one connection for the whole wait, which asks the daemon for the height of the chain at every poll
        RegtestSupport.daemonConnection().use { daemon ->
            var sleep = 500L
            while (true) {
                // the daemon names the height of the chain as a count of its blocks, while the scan of an account names
                // the index of the block it stopped at: the top of the chain is one below the daemon's count, which is
                // the target when the call does not name one
                val chain = MoneroJson.mapper.readTree(daemon.sendPathRequest("get_height", timeoutMs = 2000)).path("height").asLong(-1)

                // a scan is never at or above the chain, so a height to wait for that is one of those never ends
                if (height != null && height >= chain) throw MoneroError(
                    "the height $height to wait for is not below the top of the chain ${chain - 1}"
                )
                val target = height ?: chain - 1
                val info = post("/get_address_info", MoneroJson.serialize(mapOf("address" to address, "view_key" to viewKey)))
                val scanned = MoneroJson.mapper.readTree(info).path("scanned_block_height").asLong(-1)

                // a server answers an account that its scanner has not taken up yet with the height of the last checkpoint
                // of its database, which no chain of these tests is near, so a scan at or above the chain does not count
                // as one. the scanner can scan past the target while this waits for it, so a scan that went past the
                // target counts as one that reached it
                if (scanned >= target && scanned < chain) return

                // the wait backs off to two seconds, which a scanner that serves the accounts of the other tests
                // does not notice
                if (System.nanoTime() >= deadline) throw MoneroError(
                    "the scan never reached ${height ?: "the height of the chain"}: it is at $scanned ($info)"
                )
                Thread.sleep(sleep)
                sleep = minOf(sleep * 2, 2000L)
            }
        }
    }
}
