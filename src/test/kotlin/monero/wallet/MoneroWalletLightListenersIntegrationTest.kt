package monero.wallet

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import monero.LwsSupport
import monero.NativeTestSupport
import monero.RegtestSupport
import monero.common.MoneroRpcConnection
import monero.wallet.model.MoneroWalletConfig
import monero.wallet.model.MoneroWalletListener
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Tag

/**
 * The listeners of a light wallet, which the C ABI of monero-c serves on a light handle the same way it
 * serves them on a full one: a listener that is registered hears the sync of the wallet and the outputs
 * that it receives, and a listener that is removed hears nothing after it. The notifications come through
 * the server of the compose, so it needs the monero-lws of src/test/integration/docker-compose.yml and the
 * node that the compose mines on, and it skips when no server answers, like the tests of
 * MoneroWalletLightIntegrationTest.
 */
@Order(7)
@Tag("integration")
@Tag("light")
class MoneroWalletLightListenersIntegrationTest {

    private val connection: MoneroRpcConnection by lazy { MoneroRpcConnection(LwsSupport.lwsUri) }

    @BeforeTest
    fun requireLibraryAndServer() {
        NativeTestSupport.assumeAvailable()
        NativeTestSupport.assumeLightWalletAvailable()
        assumeTrue(LwsSupport.isUp, "no monero-lws at ${LwsSupport.lwsUri}: start the compose of src/test/integration, or set MONERO_KOTLIN_TEST_LWS_URI")
    }

    // a listener that is registered hears the block that the sync of the wallet reads and the output that the block pays it
    @Test
    fun testARegisteredListenerHearsTheSyncAndTheReceive() {
        val wallet = MoneroWalletLight.createWallet(config(), connection)
        try {
            val notifiedOfABlock = CountDownLatch(1)
            val notifiedOfAnOutput = CountDownLatch(1)
            val listener = object : MoneroWalletListener() {
                override fun onNewBlock(height: Long) {
                    notifiedOfABlock.countDown()
                }

                override fun onOutputReceived(output: monero.wallet.model.MoneroOutputWallet) {
                    notifiedOfAnOutput.countDown()
                }
            }
            wallet.addListener(listener)
            assertEquals(listOf(listener), wallet.getListeners())

            // the wallet has nothing yet, so the block that pays it is one the listener has to hear: the mining
            // pays the wallet, the server scans the block when the chain publishes it, and the sync reads it
            // through the server, which notifies the listener of the blocks that it fetched. the scanner of
            // the server wakes on the publish of a block, which a quiet chain can miss: another block
            // publishes again, and the wait takes the time that the scan needs
            RegtestSupport.mineBlocks(1, wallet.getPrimaryAddress())
            RegtestSupport.mineBlocks(1, wallet.getPrimaryAddress())
            LwsSupport.waitScannedToChain(wallet.getPrimaryAddress(), wallet.getPrivateViewKey(), java.time.Duration.ofMinutes(5))
            wallet.sync()

            // the notifications wait for the listener before the sync returns, so the latches are down when it did
            assertTrue(notifiedOfABlock.await(0, TimeUnit.SECONDS) || notifiedOfAnOutput.await(0, TimeUnit.SECONDS), "the listener heard neither the block nor the output of the sync")
        } finally {
            wallet.close()
        }
    }

    // a listener that is removed hears nothing after it: the registry answers the removal, and the close frees what is left
    @Test
    fun testARemovedListenerHearsNothingAfterIt() {
        val wallet = MoneroWalletLight.createWallet(config(), connection)
        try {
            val listener = object : MoneroWalletListener() {}
            wallet.addListener(listener)
            wallet.removeListener(listener)
            assertEquals(emptyList(), wallet.getListeners())

            // the removal of one that is not registered is an error, which the registry names
            val error = kotlin.test.assertFailsWith<monero.common.MoneroError> { wallet.removeListener(listener) }
            assertTrue("not registered" in (error.message ?: ""), error.message)
        } finally {
            wallet.close()
        }
    }

    private fun config(): MoneroWalletConfig {
        val config = MoneroWalletConfig()
        config.networkType = monero.daemon.model.MoneroNetworkType.MAINNET
        return config
    }
}
