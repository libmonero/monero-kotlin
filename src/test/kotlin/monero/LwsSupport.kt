package monero

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.io.IOException
import java.time.Duration
import kotlin.test.assertTrue
import monero.common.MoneroError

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
                assertTrue(version.contains("\"server_type\":\"monero-lws\""), "the server at $lwsUri is not a monero-lws: $version")
                true
            } catch (e: IOException) {
                Thread.sleep(1000)
                false
            } catch (e: MoneroError) {
                // the rest server answers before monero-lws is ready, so a request it refuses is the server not being up yet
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
        if (response.statusCode() != 200) throw MoneroError("POST $path answered ${response.statusCode()}: ${response.body()}")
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
        val deadline = System.nanoTime() + timeout.toNanos()
        while (true) {
            val info = post("/get_address_info", """{"address":"$address","view_key":"$viewKey"}""")
            val scanned = Regex("\"scanned_block_height\": ?([0-9]+)").find(info)?.groupValues?.get(1)?.toLong()
            val start = Regex("\"start_height\": ?([0-9]+)").find(info)?.groupValues?.get(1)?.toLong()
            val target = height ?: Regex("\"blockchain_height\": ?([0-9]+)").find(info)?.groupValues?.get(1)?.toLong()
            // the scanner can scan past the target while this waits for it, so a scan that went past the
            // target counts as one that reached it. An account that the scanner has not reached yet answers
            // a sentinel height for every field of its state, which is at or past any target yet scanned
            // nothing: only a scan that left the height it started from is a scan that ran
            if (scanned != null && target != null && scanned >= target && start != null && scanned > start) return
            if (System.nanoTime() >= deadline) throw MoneroError("the scan never reached ${height ?: "the height of the chain"}: it is at $scanned ($info)")
            Thread.sleep(500)
        }
    }
}
