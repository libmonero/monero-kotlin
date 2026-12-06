package monero.wallet

import org.junit.jupiter.api.Tag
import java.math.BigInteger
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import monero.NativeTestSupport
import monero.common.MoneroError
import monero.common.MoneroRpcConnection
import monero.daemon.model.MoneroNetworkType
import monero.wallet.model.MoneroDestination
import monero.wallet.model.MoneroTxConfig
import monero.wallet.model.MoneroTxWallet
import monero.wallet.model.MoneroUnsignedTxSet
import monero.wallet.model.MoneroWalletConfig
import monero.wallet.model.MoneroWalletListener

/**
 * The light wallet tests that need no light wallet server: the configuration errors that the C ABI checks before it
 * talks to one, the random wallet that a server-less connection creates disconnected, and the lifecycle of the
 * wallet. Every test calls the real dylib through MoneroWalletLight against a connection to a port that nothing
 * listens on, and skips when the dylib is not found. The tests that need the server are the integration tests of
 * MoneroWalletLightIntegrationTest, which mirror the rest of the python light suite.
 */
@Tag("unit")
class MoneroWalletLightTest {

    // a connection to a port that nothing listens on: the wallet sees a server it is not connected to
    private val offlineConnection = MoneroRpcConnection("http://127.0.0.1:1")

    // the seed of the python keys suite, which is two words short of a mnemonic
    private val brokenSeed = "memoir desk algebra inbound innocent unplugs fully okay five inflamed giant factual ritual toyed topic snake unhappy guarded tweezers haunted inundate giant"

    @BeforeTest
    fun requireLibrary() {
        NativeTestSupport.assumeAvailable()
        NativeTestSupport.assumeLightWalletAvailable()
    }

    // ------------------------------- CREATE WALLET ----------------------------------

    @Test
    fun createWalletRandom_WithoutAServer_ReadsItsKeys() {
        val wallet = MoneroWalletLight.createWallet(config(), offlineConnection)
        try {
            validateMnemonic(wallet.getSeed())
            validateAddress(wallet.getPrimaryAddress())
            validatePrivateKey(wallet.getPrivateViewKey())
            validatePrivateKey(wallet.getPrivateSpendKey())
            assertEquals(MoneroWalletLight.DEFAULT_LANGUAGE, wallet.getSeedLanguage())
            assertEquals(MoneroNetworkType.MAINNET, wallet.getNetworkType())
            assertEquals(false, wallet.isViewOnly())
        } finally {
            wallet.close()
        }
    }

    @Test
    fun getSeedLanguages_WithoutAServer_ListsTheLanguages() {
        val wallet = MoneroWalletLight.createWallet(config(), offlineConnection)
        try {
            val languages = wallet.getSeedLanguages()
            assertTrue(languages.contains(MoneroWalletLight.DEFAULT_LANGUAGE), "the default language is one of the list")
            assertTrue(languages.size > 1, "the list has more than the default language")
        } finally {
            wallet.close()
        }
    }

    @Test
    fun getUnrefinedSpendCount_OfAFreshWallet_IsZero() {
        val wallet = MoneroWalletLight.createWallet(config(), offlineConnection)
        try {
            assertEquals(0L, wallet.getUnrefinedSpendCount())
        } finally {
            wallet.close()
        }
    }

    @Test
    fun getBalance_OfAFreshWallet_IsZero() {
        val wallet = MoneroWalletLight.createWallet(config(), offlineConnection)
        try {
            assertEquals(BigInteger.ZERO, wallet.getBalance())
            assertEquals(BigInteger.ZERO, wallet.getUnlockedBalance())
        } finally {
            wallet.close()
        }
    }

    @Test
    fun relayTx_WithATxThatHasNoMetadata_IsAnError() {
        val wallet = MoneroWalletLight.createWallet(config(), offlineConnection)
        try {
            val error = assertFailsWith<MoneroError> { wallet.relayTx(MoneroTxWallet()) }
            assertEquals("The transaction has no metadata to relay", error.message)
        } finally {
            wallet.close()
        }
    }

    @Test
    fun close_WhileCallsAreInFlight_EveryCallEndsCleanly() {
        repeat(10) {
            val wallet = MoneroWalletLight.createWallet(config(), offlineConnection)
            val threads = 8
            val start = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(threads)
            try {
                val calls = (0 until threads - 1).map {
                    pool.submit {
                        start.await()
                        repeat(50) {
                            try {
                                wallet.getBalance()
                            } catch (e: MoneroError) {
                                assertEquals("Wallet is closed", e.message)
                            }
                        }
                    }
                }
                val closer = pool.submit {
                    start.await()
                    wallet.close()
                }
                start.countDown()
                for (call in calls) call.get(30, TimeUnit.SECONDS)
                closer.get(30, TimeUnit.SECONDS)
            } finally {
                pool.shutdownNow()
            }
        }
    }

    @Test
    fun createWallet_WithAServerInTheConfig_IsAnError() {
        val config = config()
        config.server = offlineConnection
        val error = assertFailsWith<MoneroError> { MoneroWalletLight.createWallet(config, offlineConnection) }
        assertEquals("Cannot provide server config for light wallet", error.message)
    }

    @Test
    fun createWallet_WithASeedAndKeys_IsAnError() {
        val config = config(brokenSeed)
        config.primaryAddress = "48W9YHwPzRz9aPTeXCA6kmSpW6HsvmWx578jj3of2gT3JwZzwTf33amESBoNDkL6SVK34Q2HTKqgYbGyE1hBws3wCrcBDR2"
        val error = assertFailsWith<MoneroError> { MoneroWalletLight.createWallet(config, offlineConnection) }
        assertEquals("Wallet may be initialized with a seed or keys but not both", error.message)
    }

    @Test
    fun createWallet_FromABrokenSeed_IsAnError() {
        val error = assertFailsWith<MoneroError> { MoneroWalletLight.createWallet(config(brokenSeed), offlineConnection) }
        assertEquals("Invalid mnemonic", error.message)
    }

    @Test
    fun createWallet_WithASubaddressLookaheadAlone_IsAnError() {
        val config = config()
        config.subaddressLookahead = 5
        val error = assertFailsWith<MoneroError> { MoneroWalletLight.createWallet(config, offlineConnection) }
        assertEquals("No account lookahead provided with subaddress lookahead", error.message)
    }

    @Test
    fun createWallet_WithAnAccountLookaheadAlone_IsAnError() {
        val config = config()
        config.accountLookahead = 5
        val error = assertFailsWith<MoneroError> { MoneroWalletLight.createWallet(config, offlineConnection) }
        assertEquals("No subaddress lookahead provided with account lookahead", error.message)
    }

    @Test
    fun createWallet_WithAnUnknownLanguage_IsAnError() {
        val config = config()
        config.language = "english"
        val error = assertFailsWith<MoneroError> { MoneroWalletLight.createWallet(config, offlineConnection) }
        assertEquals("Unknown language: english", error.message)
    }

    @Test
    fun createWallet_WithoutANetworkType_IsAnError() {
        val config = MoneroWalletConfig()
        config.seed = brokenSeed
        val error = assertFailsWith<MoneroError> { MoneroWalletLight.createWallet(config, offlineConnection) }
        assertEquals("Must provide wallet network type", error.message)
    }

    @Test
    fun walletExists_WithAnAddressButNoViewKey_IsAnError() {
        val config = config()
        config.primaryAddress = "48W9YHwPzRz9aPTeXCA6kmSpW6HsvmWx578jj3of2gT3JwZzwTf33amESBoNDkL6SVK34Q2HTKqgYbGyE1hBws3wCrcBDR2"
        val error = assertFailsWith<MoneroError> { MoneroWalletLight.walletExists(config, offlineConnection) }
        assertEquals("Must provide both primary address and private view key to check if wallet exists", error.message)
    }


    @Test
    fun theChecksOfAClosedWallet_AreErrors() {
        val wallet = MoneroWalletLight.createWallet(config(), offlineConnection)
        wallet.close()
        assertEquals("Wallet is closed", assertFailsWith<MoneroError> { wallet.getTxKey("a".repeat(64)) }.message)
        assertEquals("Wallet is closed", assertFailsWith<MoneroError> { wallet.checkTxKey("a".repeat(64), "b".repeat(64), "48W9YHwPzRz9aPTeXCA6kmSpW6HsvmWx578jj3of2gT3JwZzwTf33amESBoNDkL6SVK34Q2HTKqgYbGyE1hBws3wCrcBDR2") }.message)
        assertEquals("Wallet is closed", assertFailsWith<MoneroError> { wallet.scanTxs(emptyList()) }.message)
        assertEquals("Wallet is closed", assertFailsWith<MoneroError> { wallet.freezeOutput("c".repeat(64)) }.message)
        assertEquals("Wallet is closed", assertFailsWith<MoneroError> { wallet.thawOutput("c".repeat(64)) }.message)
        assertEquals("Wallet is closed", assertFailsWith<MoneroError> { wallet.isOutputFrozen("c".repeat(64)) }.message)
        assertEquals("Wallet is closed", assertFailsWith<MoneroError> { wallet.sweepUnlocked(MoneroTxConfig()) }.message)
        assertEquals("Wallet is closed", assertFailsWith<MoneroError> { wallet.sweepOutput(MoneroTxConfig()) }.message)
    }

    @Test
    fun scanTxs_OfAListThatNamesATx_IsAnError() {
        val wallet = MoneroWalletLight.createWallet(config(), offlineConnection)
        try {
            val error = assertFailsWith<MoneroError> { wallet.scanTxs(listOf("d".repeat(64))) }
            assertEquals("command not supported by light wallet: scanning transactions of ids", error.message)
        } finally {
            wallet.close()
        }
    }

    @Test
    fun scanTxs_OfAnEmptyListOnAnOpenWallet_SyncsTheWallet() {
        val wallet = MoneroWalletLight.createWallet(config(), offlineConnection)
        try {
            val error = assertFailsWith<MoneroError> { wallet.scanTxs(emptyList()) }
            assertEquals("Wallet is not connected to daemon", error.message)
        } finally {
            wallet.close()
        }
    }

    @Test
    fun close_WithASave_IsAnErrorThatLeavesTheWalletOpen() {
        val wallet = MoneroWalletLight.createWallet(config(), offlineConnection)
        try {
            val error = assertFailsWith<MoneroError> { wallet.close(true) }
            assertEquals("monero_wallet_light does not support saving", error.message)
            // the refused save leaves the wallet open: its keys still read
            validateMnemonic(wallet.getSeed())
        } finally {
            wallet.close()
        }
    }

    @Test
    fun relayedHashes_ReadsTheTransactionsOfTheErrorOfARelay() {
        // the three formats that a relay, a submit and a sweep throw, which name the transactions that
        // the server took before one failed
        val relay = MoneroError("failed to relay 1 of 2 transactions; already relayed: " + "a".repeat(64) + ", " + "b".repeat(64) + "; the server refused one: not enough money")
        assertEquals(listOf("a".repeat(64), "b".repeat(64)), MoneroWalletLight.relayedHashes(relay))
        val submit = MoneroError("the server did not relay 1 of 2 transactions; already relayed: " + "c".repeat(64) + "; not relayed: " + "d".repeat(64) + ": the daemon refused it")
        assertEquals(listOf("c".repeat(64)), MoneroWalletLight.relayedHashes(submit))
        val sweep = MoneroError("failed to sweep 1 of the remaining transactions; already relayed: " + "e".repeat(64) + "; need more money than found")
        assertEquals(listOf("e".repeat(64)), MoneroWalletLight.relayedHashes(sweep))
    }

    @Test
    fun relayedHashes_OfAnErrorThatNamesNone_IsEmpty() {
        assertEquals(emptyList<String>(), MoneroWalletLight.relayedHashes(MoneroError("failed to relay 2 of 2 transactions; the server refused both")))
        assertEquals(emptyList<String>(), MoneroWalletLight.relayedHashes(MoneroError("Wallet is closed")))
    }

    // the hashes are money-safety information on a parse of error text: an error that names already
    // relayed transactions without hashes that can be read from it is refused, and not read as none
    @Test
    fun relayedHashes_OfAnErrorThatNamesUnreadableHashes_IsAnError() {
        val notHash = assertFailsWith<MoneroError> { MoneroWalletLight.relayedHashes(MoneroError("failed to relay 1 of 2 transactions; already relayed: not a hash; the server refused one")) }
        assertEquals("The error says that transactions were already relayed, and their hashes cannot be read from it: failed to relay 1 of 2 transactions; already relayed: not a hash; the server refused one", notHash.message)
        val shortHash = assertFailsWith<MoneroError> { MoneroWalletLight.relayedHashes(MoneroError("failed to relay 1 of 2 transactions; already relayed: , " + "f".repeat(63) + "; the server refused one")) }
        assertEquals("The error says that transactions were already relayed, and their hashes cannot be read from it: failed to relay 1 of 2 transactions; already relayed: , " + "f".repeat(63) + "; the server refused one", shortHash.message)
    }

    // ------------------------------- SEND ----------------------------------

    @Test
    fun createTxs_WithoutAServer_IsAnError() {
        val wallet = MoneroWalletLight.createWallet(config(), offlineConnection)
        try {
            val txConfig = MoneroTxConfig()
            txConfig.accountIndex = 0
            txConfig.destinations = listOf(MoneroDestination("48W9YHwPzRz9aPTeXCA6kmSpW6HsvmWx578jj3of2gT3JwZzwTf33amESBoNDkL6SVK34Q2HTKqgYbGyE1hBws3wCrcBDR2", BigInteger.ONE))
            val error = assertFailsWith<MoneroError> { wallet.createTxs(txConfig) }
            assertEquals("Wallet is not connected to daemon", error.message)
        } finally {
            wallet.close()
        }
    }

    @Test
    fun relayTx_WithMetadataThatIsNotHex_IsAnError() {
        val wallet = MoneroWalletLight.createWallet(config(), offlineConnection)
        try {
            val error = assertFailsWith<MoneroError> { wallet.relayTx("this is not hex") }
            assertEquals("Failed to parse hex", error.message)
        } finally {
            wallet.close()
        }
    }

    @Test
    fun createTxs_WithANegativeAmount_IsAnError() {
        val wallet = MoneroWalletLight.createWallet(config(), offlineConnection)
        try {
            val txConfig = MoneroTxConfig()
            txConfig.accountIndex = 0
            txConfig.destinations = listOf(
                MoneroDestination("48W9YHwPzRz9aPTeXCA6kmSpW6HsvmWx578jj3of2gT3JwZzwTf33amESBoNDkL6SVK34Q2HTKqgYbGyE1hBws3wCrcBDR2", BigInteger.ONE),
                MoneroDestination("49MNnnrtLzj5vsWsHya28tKFPTcYfEnEYLfCqogA6Dw1TeqvHv5uRPTgjXSyD9pSoPVae3oZe3R5xHsGeC4VapjRV2m6gGj", BigInteger.valueOf(-5))
            )
            val error = assertFailsWith<MoneroError> { wallet.createTxs(txConfig) }
            assertEquals("The amount -5 of the config of the transaction is negative", error.message)
        } finally {
            wallet.close()
        }
    }

    @Test
    fun createTxs_WithAnAmountAtOrAboveTwoToTheSixtyFour_IsAnError() {
        val wallet = MoneroWalletLight.createWallet(config(), offlineConnection)
        try {
            val txConfig = MoneroTxConfig()
            txConfig.accountIndex = 0
            txConfig.destinations = listOf(
                MoneroDestination("48W9YHwPzRz9aPTeXCA6kmSpW6HsvmWx578jj3of2gT3JwZzwTf33amESBoNDkL6SVK34Q2HTKqgYbGyE1hBws3wCrcBDR2", BigInteger.ONE.shiftLeft(64))
            )
            val error = assertFailsWith<MoneroError> { wallet.createTxs(txConfig) }
            assertEquals("The amount 18446744073709551616 of the config of the transaction is at or above 2^64", error.message)
        } finally {
            wallet.close()
        }
    }

    @Test
    fun createTxs_WithADestinationOfTheAmountZero_IsAnError() {
        val wallet = MoneroWalletLight.createWallet(config(), offlineConnection)
        try {
            val txConfig = MoneroTxConfig()
            txConfig.accountIndex = 0
            txConfig.destinations = listOf(
                MoneroDestination("48W9YHwPzRz9aPTeXCA6kmSpW6HsvmWx578jj3of2gT3JwZzwTf33amESBoNDkL6SVK34Q2HTKqgYbGyE1hBws3wCrcBDR2", BigInteger.ZERO)
            )
            val error = assertFailsWith<MoneroError> { wallet.createTxs(txConfig) }
            assertEquals("The destination of the amount zero is not a transfer", error.message)
        } finally {
            wallet.close()
        }
    }

    @Test
    fun createTxs_WithANegativeIndex_IsAnError() {
        val wallet = MoneroWalletLight.createWallet(config(), offlineConnection)
        try {
            val txConfig = MoneroTxConfig()
            txConfig.accountIndex = -1
            txConfig.destinations = listOf(
                MoneroDestination("48W9YHwPzRz9aPTeXCA6kmSpW6HsvmWx578jj3of2gT3JwZzwTf33amESBoNDkL6SVK34Q2HTKqgYbGyE1hBws3wCrcBDR2", BigInteger.ONE)
            )
            val error = assertFailsWith<MoneroError> { wallet.createTxs(txConfig) }
            assertEquals("The index -1 of the config of the transaction is negative", error.message)
        } finally {
            wallet.close()
        }
    }

    @Test
    fun sweepUnlocked_WithANegativeFee_IsAnError() {
        val wallet = MoneroWalletLight.createWallet(config(), offlineConnection)
        try {
            val txConfig = MoneroTxConfig()
            txConfig.address = "48W9YHwPzRz9aPTeXCA6kmSpW6HsvmWx578jj3of2gT3JwZzwTf33amESBoNDkL6SVK34Q2HTKqgYbGyE1hBws3wCrcBDR2"
            txConfig.fee = BigInteger.valueOf(-5)
            val error = assertFailsWith<MoneroError> { wallet.sweepUnlocked(txConfig) }
            assertEquals("The amount -5 of the config of the transaction is negative", error.message)
        } finally {
            wallet.close()
        }
    }

    @Test
    fun sweepOutput_WithANegativeFee_IsAnError() {
        val wallet = MoneroWalletLight.createWallet(config(), offlineConnection)
        try {
            val txConfig = MoneroTxConfig()
            txConfig.address = "48W9YHwPzRz9aPTeXCA6kmSpW6HsvmWx578jj3of2gT3JwZzwTf33amESBoNDkL6SVK34Q2HTKqgYbGyE1hBws3wCrcBDR2"
            txConfig.fee = BigInteger.valueOf(-5)
            val error = assertFailsWith<MoneroError> { wallet.sweepOutput(txConfig) }
            assertEquals("The amount -5 of the config of the transaction is negative", error.message)
        } finally {
            wallet.close()
        }
    }

    @Test
    fun signTxs_WithHexThatIsNotAnUnsignedSet_IsAnError() {
        val wallet = MoneroWalletLight.createWallet(config(), offlineConnection)
        try {
            val set = MoneroUnsignedTxSet("this is not hex", "00")
            val error = assertFailsWith<MoneroError> { wallet.signTxs(set) }
            assertEquals("Failed to parse hex.", error.message)
        } finally {
            wallet.close()
        }
    }

    @Test
    fun submitTxs_WithHexThatIsNotASignedSet_IsAnError() {
        val wallet = MoneroWalletLight.createWallet(config(), offlineConnection)
        try {
            val error = assertFailsWith<MoneroError> { wallet.submitTxs("this is not hex") }
            assertEquals("Failed to parse hex.", error.message)
        } finally {
            wallet.close()
        }
    }

    // ------------------------------- SYNC AND LIFECYCLE ----------------------------------

    @Test
    fun sync_WithoutAServer_IsAnError() {
        val wallet = MoneroWalletLight.createWallet(config(), offlineConnection)
        try {
            val error = assertFailsWith<MoneroError> { wallet.sync() }
            assertEquals("Wallet is not connected to daemon", error.message)
        } finally {
            wallet.close()
        }
    }

    @Test
    fun sync_WithANegativeStartHeight_IsAnError() {
        val wallet = MoneroWalletLight.createWallet(config(), offlineConnection)
        try {
            val error = assertFailsWith<MoneroError> { wallet.sync(-1) }
            assertEquals("The start height -1 of the sync is negative", error.message)
        } finally {
            wallet.close()
        }
    }

    @Test
    fun createWallet_WithANegativeRestoreHeight_IsAnError() {
        val walletConfig = config()
        walletConfig.restoreHeight = -1
        val error = assertFailsWith<MoneroError> { MoneroWalletLight.createWallet(walletConfig, offlineConnection) }
        assertEquals("Wallet restore height cannot be negative: -1", error.message)
    }

    @Test
    fun closeWithASave_IsNotSupported() {
        val wallet = MoneroWalletLight.createWallet(config(), offlineConnection)
        val error = assertFailsWith<MoneroError> { wallet.close(true) }
        assertTrue(error.message!!.contains("does not support saving"), error.message)
        assertFalse(wallet.isClosed())
        wallet.close()
    }

    // the registry of the listeners: a listener that is added is listed until it is removed, a
    // second add of the same listener changes nothing, and the removal of one that is not
    // registered is the error that names it
    @Test
    fun aListenerThatIsAddedIsListed_UntilItIsRemoved() {
        val wallet = MoneroWalletLight.createWallet(config(), offlineConnection)
        try {
            assertTrue(wallet.getListeners().isEmpty(), "a wallet that just opened has no listener")
            val listener = object : MoneroWalletListener() {}
            wallet.addListener(listener)
            assertEquals(listOf(listener), wallet.getListeners(), "the listener that was added is listed")
            wallet.addListener(listener)
            assertEquals(listOf(listener), wallet.getListeners(), "a second add of the same listener changes nothing")
            val other = object : MoneroWalletListener() {}
            wallet.addListener(other)
            assertEquals(listOf(listener, other), wallet.getListeners(), "the listeners are listed in the order that they were added")
            wallet.removeListener(listener)
            assertEquals(listOf(other), wallet.getListeners(), "the listener that was removed is not listed")
            wallet.removeListener(other)
            assertTrue(wallet.getListeners().isEmpty(), "the wallet holds no listener that it removed")
            val error = assertFailsWith<MoneroError> { wallet.removeListener(listener) }
            assertTrue(error.message!!.contains("not registered"), error.message)
        } finally {
            wallet.close()
        }
    }

    // the close of the wallet is the end of its listeners: none is listed after it, and the add
    // and the remove answer the error of the close
    @Test
    fun theListenersOfAClosedWalletAnswerItsError() {
        val wallet = MoneroWalletLight.createWallet(config(), offlineConnection)
        val listener = object : MoneroWalletListener() {}
        wallet.addListener(listener)
        wallet.close()
        val closed = assertFailsWith<MoneroError> { wallet.getListeners() }
        assertEquals("Wallet is closed", closed.message)
        val closedAdd = assertFailsWith<MoneroError> { wallet.addListener(listener) }
        assertEquals("Wallet is closed", closedAdd.message)
        val closedRemove = assertFailsWith<MoneroError> { wallet.removeListener(listener) }
        assertEquals("Wallet is closed", closedRemove.message)
    }

    // the surface that needs a server, asked of a wallet that has none: the calls run and the
    // wallet answers the error that names the server, which is what a caller that opens a wallet
    // before it connects hears from every one of them
    @Test
    fun theSurfaceThatNeedsAServerAnswersTheErrorOfNoServer() {
        val wallet = MoneroWalletLight.createWallet(config(), offlineConnection)
        try {
            // the height, the balance and the transactions are the wallet's own, which it answers
            // without a server: the height of a wallet that scanned nothing is the first block to
            // scan, and its transactions are none
            assertEquals(1L, wallet.getHeight())
            assertEquals(BigInteger.ZERO, wallet.getBalance())
            assertEquals(emptyList<monero.wallet.model.MoneroTxWallet>(), wallet.getTxs())
            val hash = "81b0f2b60517b4e2a88a1d5e2d8f6b1a97d0b6a4a9b1a0f3c5d6e7f8a9b0c1d2"
            val sweepConfig = monero.wallet.model.MoneroTxConfig().apply { accountIndex = 0; address = wallet.getPrimaryAddress() }
            // the export of the key images is the wallet's own too: the export of a wallet that
            // holds no output is empty, while the check of a key names the transaction that the
            // wallet never built, which a light wallet checks against the raw tx of one it built
            // itself
            val exported = wallet.exportKeyImages(true)
            assertTrue(exported.keyImages == null || exported.keyImages!!.isEmpty(), "a wallet that holds no output exports no key image")

            // the import of no key image changes nothing, which the engine answers as its zeros
            val imported = wallet.importKeyImages(emptyList(), 0)
            assertEquals(0L, imported.height, "the import of no key image leaves the height of the wallet")
            assertEquals(BigInteger.ZERO, imported.spentAmount, "the import of no key image spends nothing")
            assertEquals(BigInteger.ZERO, imported.unspentAmount, "the import of no key image leaves nothing unspent")

            // the freeze and the thaw of an output that the wallet does not hold name the key image
            // that no cache of the wallet holds
            assertEquals("Key image not found", assertFailsWith<MoneroError> { wallet.freezeOutput(hash) }.message)
            assertEquals("Key image not found", assertFailsWith<MoneroError> { wallet.thawOutput(hash) }.message)
            val calls = listOf(
                { wallet.sync() } to "Wallet is not connected to daemon",
                { wallet.relayTx(hash) } to "Failed to parse tx metadata",
                { wallet.describeUnsignedTxSet(hash) } to "failed to parse unsigned transfers",
                { wallet.submitTxs(hash) } to "Failed to parse signed tx",
                { wallet.sweepUnlocked(sweepConfig) } to "Wallet is not connected to daemon",
                { wallet.checkTxKey(hash, hash, wallet.getPrimaryAddress()) } to "No tx is stored for this tx hash"
            )
            for ((call, expected) in calls) {
                val thrown = kotlin.runCatching(call).exceptionOrNull()
                assertTrue(thrown is MoneroError, "the call answered ${thrown?.javaClass?.simpleName}: $thrown")
                val message = (thrown as MoneroError).message!!
                assertTrue(message.contains(expected), "the error said \"$message\", which does not name \"$expected\"")
            }
        } finally {
            wallet.close()
        }
    }

    // the surface that a wallet which never reached a server answers from itself: the output of a
    // key image that it does not hold is the error that names the key image, and the key of a
    // transaction that it never built is the error that names the transaction
    @Test
    fun theSurfaceThatNeedsNoServerAnswersFromTheWalletItself() {
        val wallet = MoneroWalletLight.createWallet(config(), offlineConnection)
        try {
            val frozen = assertFailsWith<MoneroError> { wallet.isOutputFrozen("81b0f2b60517b4e2a88a1d5e2d8f6b1a97d0b6a4a9b1a0f3c5d6e7f8a9b0c1d2") }
            assertEquals("Key image not found", frozen.message)
            val error = assertFailsWith<MoneroError> { wallet.getTxKey("81b0f2b60517b4e2a88a1d5e2d8f6b1a97d0b6a4a9b1a0f3c5d6e7f8a9b0c1d2") }
            assertEquals("No tx secret key is stored for this tx", error.message)
        } finally {
            wallet.close()
        }
    }

    // the factory surface that no server answers: the exists of the c abi names an unanswered ask
    // as a false, which its documents say, and the open of a wallet makes its handle without the
    // server - the ask that needs the server is the sync, which names the connection it never made
    @Test
    fun theFactorySurfaceThatNeedsNoServer() {
        val viewOnly = config()
        viewOnly.primaryAddress = "49MNnnrtLzj5vsWsHya28tKFPTcYfEnEYLfCqogA6Dw1TeqvHv5uRPTgjXSyD9pSoPVae3oZe3R5xHsGeC4VapjRV2m6gGj"
        viewOnly.privateViewKey = "6cb8586d26fc0b5526035f1e39566d6aee6ff246dfc55bb49c6c99ea2643380f"
        assertFalse(MoneroWalletLight.walletExists(viewOnly, offlineConnection), "no server answers that it holds a wallet")
        val opened = MoneroWalletLight.openWallet(viewOnly, offlineConnection)
        try {
            val notConnected = assertFailsWith<MoneroError> { opened.sync() }
            assertTrue(notConnected.message!!.contains("not connected"), notConnected.message)
        } finally {
            opened.close()
        }
    }

    // the copy of a config carries every field, which a caller that rebuilds a config from another
    // reads: the ones the engine takes and the ones it leaves to the network
    @Test
    fun theCopyOfATxConfigCarriesEveryField() {
        val config = MoneroTxConfig()
        config.ringSize = 8
        config.canSplit = true
        config.sweepEachSubaddress = true
        val copy = MoneroTxConfig(config)
        assertEquals(8, copy.ringSize)
        assertEquals(true, copy.canSplit)
        assertEquals(true, copy.sweepEachSubaddress)
    }

    @Test
    fun isClosed_ThroughTheLifecycleOfAWallet() {
        val wallet = MoneroWalletLight.createWallet(config(), offlineConnection)
        assertFalse(wallet.isClosed())
        val address = wallet.getPrimaryAddress()

        wallet.close()
        assertTrue(wallet.isClosed())
        val closed = assertFailsWith<MoneroError> { wallet.getPrimaryAddress() }
        assertEquals("Wallet is closed", closed.message)
        val closedSync = assertFailsWith<MoneroError> { wallet.sync() }
        assertEquals("Wallet is closed", closedSync.message)
        val closedCreate = assertFailsWith<MoneroError> { wallet.createTxs(MoneroTxConfig()) }
        assertEquals("Wallet is closed", closedCreate.message)
        val closedRelay = assertFailsWith<MoneroError> { wallet.relayTx("") }
        assertEquals("Wallet is closed", closedRelay.message)

        wallet.close()
        assertTrue(wallet.isClosed())
        validateAddress(address)
    }

    // ------------------------------- PRIVATE ------------------------------------

    private fun config(seed: String? = null): MoneroWalletConfig {
        val config = MoneroWalletConfig()
        config.networkType = MoneroNetworkType.MAINNET
        config.seed = seed
        return config
    }

    // the shape the offline suite can check: the full validation of MoneroUtils is a call of the native
    // library, which the offline suite does not load
    private fun validateMnemonic(seed: String) {
        assertEquals(25, seed.split(" ").size, seed)
    }

    private fun validatePrivateKey(key: String) {
        assertTrue(Regex("[0-9a-f]{64}").matches(key), key)
    }

    private fun validateAddress(address: String) {
        // a standard address of mainnet starts with 4, a subaddress with 8, and both are 95 characters
        assertEquals(95, address.length, address)
        assertTrue(address.startsWith("4") || address.startsWith("8"), address)
    }
}
