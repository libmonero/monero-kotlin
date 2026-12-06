package monero.wallet

import com.fasterxml.jackson.core.type.TypeReference
import com.sun.jna.Pointer
import com.sun.jna.ptr.ByteByReference
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.LongByReference
import com.sun.jna.ptr.PointerByReference
import java.math.BigInteger
import monero.common.MoneroError
import monero.common.MoneroJson
import monero.common.MoneroUtils
import monero.internal.SizeT
import monero.common.MoneroRpcConnection
import monero.daemon.model.MoneroNetworkType
import monero.internal.MoneroC
import monero.internal.MoneroNative
import monero.internal.NativeWorker
import monero.daemon.model.MoneroKeyImage
import monero.wallet.model.MoneroKeyImageExportResult
import monero.wallet.model.MoneroKeyImageImportResult
import monero.wallet.model.MoneroSyncResult
import monero.wallet.model.MoneroUnsignedTxSet
import monero.wallet.model.MoneroWalletListener
import monero.wallet.model.MoneroTxConfig
import monero.wallet.model.MoneroTxQuery
import monero.wallet.model.MoneroTxWallet
import monero.wallet.model.MoneroWalletBlocksResult
import monero.wallet.model.MoneroWalletConfig
import monero.wallet.model.MoneroCheckTx

/**
 * Implements a light wallet: the keys and the addresses of an account, scanned through a
 * [monero-lws](https://github.com/vtnerd/monero-lws) server, which is why the wallet needs no monerod and no wallet
 * files of its own. It is the light wallet of monero-cpp behind the C ABI of monero-c, created or opened with the
 * connection of the server. Close it to release the native handle.
 *
 * The wallet lives in memory: closing it with a save is an error, and a wallet that is opened again supplies the
 * restore height of its first scan, which no file keeps. The getters read the cache of the wallet, so a fresh handle
 * has to sync with the server before its balances.
 *
 * The calls of a wallet run one after the other on a thread of their own, since the C ABI allows one thread per
 * wallet handle.
 */
interface MoneroWalletLight : AutoCloseable {

    // ------------------------------- KEYS, SEED AND ADDRESSES ----------------------------------

    /**
     * Get the mnemonic seed of the wallet.
     *
     * @return the 25 words of the seed
     * @throws MoneroError if the wallet is closed, or it is view-only, which has no seed
     */
    fun getSeed(): String

    /**
     * Get the language that the seed of the wallet is written in.
     *
     * @return the name of the language
     * @throws MoneroError if the wallet is closed, or it is view-only, which has no seed
     */
    fun getSeedLanguage(): String

    /**
     * Get the languages that a seed can be written in. The call needs no wallet, since monero-c has the list of the
     * languages itself.
     *
     * @return the names of the languages
     * @throws MoneroError if the native library fails
     */
    fun getSeedLanguages(): List<String>

    /**
     * Get the private view key of the wallet.
     *
     * @return the key in hexadecimal
     * @throws MoneroError if the wallet is closed
     */
    fun getPrivateViewKey(): String

    /**
     * Get the private spend key of the wallet.
     *
     * @return the key in hexadecimal
     * @throws MoneroError if the wallet is closed, or it is view-only, which has no spend key
     */
    fun getPrivateSpendKey(): String

    /**
     * Get the primary address of the wallet, which is the address of account 0 and subaddress 0.
     *
     * @return the primary address
     * @throws MoneroError if the wallet is closed
     */
    fun getPrimaryAddress(): String

    // ------------------------------- SYNC AND THE CHAIN ----------------------------------

    /**
     * Synchronize the wallet with its light wallet server. The caller waits while the call runs on the
     * thread of the wallet's calls.
     *
     * @param startHeight is the height to sync from, which a light wallet does not read: the scan
     * of an account starts at the height that the account restores from, since the server holds the
     * height that the account was imported at, and no start height above or below it moves the scan
     * @return the result of the sync
     * @throws MoneroError if the wallet is closed, it is not connected to the server, or the start height is
     * negative
     */
    fun sync(startHeight: Long? = null): MoneroSyncResult

    /**
     * Get the height that the wallet has scanned to, which is the next block to scan.
     *
     * @return the height
     * @throws MoneroError if the wallet is closed
     */
    fun getHeight(): Long

    /**
     * Get the balance of the wallet, including the funds that are still locked.
     *
     * @return the balance in atomic units
     * @throws MoneroError if the wallet is closed
     */
    fun getBalance(): BigInteger

    /**
     * Get the unlocked balance of the wallet, which is the balance without the funds that are still locked.
     *
     * @return the unlocked balance in atomic units
     * @throws MoneroError if the wallet is closed
     */
    fun getUnlockedBalance(): BigInteger

    /**
     * Get the transactions of the wallet. A block of the answer holds its miner
     * transaction twice, in its transactions and as its miner transaction, which is the block model of monero-cpp:
     * this flattens the transactions of the blocks.
     *
     * @param query is the query that the transactions have to match, or null for all of them
     * @return the transactions of the wallet
     * @throws MoneroError if the wallet is closed
     */
    fun getTxs(query: MoneroTxQuery? = null): List<MoneroTxWallet>

    /**
     * Sweep the unlocked funds of the wallet, of one of its accounts or of some of its subaddresses, into an
     * address. The sweep makes as many transactions as the outputs need, and an output that the wallet froze is
     * not swept: the sweep takes the unlocked and unfrozen money that the server lists. The transactions are
     * relayed only when the config says so: a transaction that is not relayed carries the metadata that
     * [relayTx] takes. A light wallet server does not sync the pool of its daemon, so a relayed transaction
     * reaches the wallets when a block holds it.
     *
     * @param config is the configuration of the sweep, which names the account to sweep and the one address to
     * sweep into, and says whether to relay
     * @return the transactions that the sweep makes, with their fee and their metadata
     * @throws MoneroError if the wallet is closed, it is not connected to the server, the configuration is
     * invalid, the wallet is view-only and the config says to relay, the wallet has no unlocked and unfrozen
     * money to sweep, or the server refuses a transaction that the config says to relay
     */
    fun sweepUnlocked(config: MoneroTxConfig): List<MoneroTxWallet>

    /**
     * Sweep one output of the wallet, the one with the key image that the config names, into the one address
     * that the config names. An output that the wallet froze is not swept: the sweep says the output is
     * unspendable. The transaction is relayed only when the config says so: a transaction that is not relayed
     * carries the metadata that [relayTx] takes.
     *
     * @param config is the configuration of the sweep, which names the key image of the output and the one
     * address to sweep into, and says whether to relay
     * @return the transaction that the sweep makes, with its fee and its metadata
     * @throws MoneroError if the wallet is closed, it is not connected to the server, the configuration is
     * invalid, the wallet is view-only and the config says to relay, the output is spent, frozen or still
     * locked, or the server refuses a transaction that the config says to relay
     */
    fun sweepOutput(config: MoneroTxConfig): MoneroTxWallet

    /**
     * Create one or more transactions that transfer funds from the wallet, through the RingCT construction of
     * monero-cpp. The transactions are relayed only when the config says so: a transaction that is not relayed
     * carries the metadata that [relayTx] takes. A light wallet server does not sync the
     * pool of its daemon, so a relayed transaction reaches the wallets when a block holds it.
     *
     * @param config is the configuration of the transfer, which names the account to send from and the
     * destinations, and says whether to relay
     * @return the transactions that the config makes, with their fee and their metadata
     * @throws MoneroError if the wallet is closed, it is not connected to the server, the configuration is invalid,
     * the wallet is view-only and the config says to relay, the wallet has less unlocked money than the transfer
     * and its fee need, or the server refuses a transaction that the config says to relay
     */
    fun createTxs(config: MoneroTxConfig): List<MoneroTxWallet>

    /**
     * Relay a transaction that [createTxs] made without relaying, from its metadata.
     *
     * @param txMetadata is the metadata of the transaction, which a transaction of [createTxs] carries
     * @return the hash of the relayed transaction
     * @throws MoneroError if the wallet is closed, the metadata is not the metadata of a transaction, or the server
     * refuses the transaction
     */
    fun relayTx(txMetadata: String): String

    /**
     * Relay a transaction that [createTxs] made without relaying, from the transaction itself, through its
     * metadata.
     *
     * @param tx is the transaction to relay, which [createTxs] returned
     * @return the hash of the relayed transaction
     * @throws MoneroError if the wallet is closed, the transaction has no metadata, or the server refuses the
     * transaction
     */
    fun relayTx(tx: MoneroTxWallet): String

    /**
     * Describe the transactions of an unsigned set, which answers the set bound to the commitment that
     * [signTxs] checks.
     *
     * @param unsignedTxHex is the hex of the unsigned set, which a transaction of [createTxs] carries
     * @return the unsigned set with its commitment
     * @throws MoneroError if the wallet is closed, the hex is not the hex of an unsigned set, or the
     * described set answers no commitment
     */
    fun describeUnsignedTxSet(unsignedTxHex: String): MoneroUnsignedTxSet

    /**
     * Sign the transactions of a described set, which checks that the hex still carries the set that
     * its commitment names before the wallet signs. The wallet has to hold the spend key of its
     * address, which a wallet that only reads does not have.
     *
     * @param unsignedTxSet is the described set, which [describeUnsignedTxSet] answered
     * @return the transactions of the signed set
     * @throws MoneroError if the wallet is closed, the wallet has no spend key, the hex is not the hex
     * of an unsigned set, or the set does not match the commitment
     */
    fun signTxs(unsignedTxSet: MoneroUnsignedTxSet): List<MoneroTxWallet>

    /**
     * Submit the transactions that [signTxs] signed, from the hex of their signed set, which the server relays.
     *
     * @param signedTxHex is the hex of the signed set, which a transaction of [signTxs] carries
     * @return the hashes of the submitted transactions
     * @throws MoneroError if the wallet is closed, or the server refuses a transaction
     */
    fun submitTxs(signedTxHex: String): List<String>

    /**
     * Get the number of candidate spends that the last sync could not verify, which is greater than zero only for a
     * view-only wallet without imported key images. While it is not zero, the balances are the ones of the server,
     * which the wallet can not refine.
     *
     * @return the number of unrefined spends
     * @throws MoneroError if the wallet is closed
     */
    fun getUnrefinedSpendCount(): Long

    /**
     * Get the secret key of a transaction that the wallet built, which the wallet keeps when it builds one.
     *
     * @param txHash is the hash of the transaction
     * @return the secret key of the transaction, which the c abi wipes when it frees the string
     * @throws MoneroError if the wallet is closed, the hash is not valid, or the wallet did not keep a key of the
     * transaction
     */
    fun getTxKey(txHash: String): String

    /**
     * Check that a transaction paid an address, with the secret key of the transaction. A light wallet server does not
     * carry the transactions of the chain, so the wallet checks the ones it built itself and refuses the rest.
     *
     * @param txHash is the hash of a transaction that the wallet built
     * @param txKey is the secret key of the transaction
     * @param address is the address that the transaction paid
     * @return the result of the check: how much the address received, and whether the transaction is in the pool or how
     * many confirmations it has. A key that is not the one of the transaction is not an error: the result says it is
     * not good
     * @throws MoneroError if the wallet is closed, the wallet did not build the transaction, or the hash, the key or
     * the address is not valid
     */
    fun checkTxKey(txHash: String, txKey: String, address: String): MoneroCheckTx

    /**
     * Export the signed key images of the wallet, which a wallet that only reads imports to know which of
     * its outputs were spent. The signature of each one is made over the one-time key of the output it
     * spends, which the server checks: a signature that the export made over another key never passes
     * the check.
     *
     * @param all is true to export all the key images, and false to export the ones since the last export
     * @return the key images, and the index of the first among the outputs of the wallet
     * @throws MoneroError if the wallet is closed, or it is not connected to the server
     */
    fun exportKeyImages(all: Boolean): MoneroKeyImageExportResult

    /**
     * Import the signed key images of the outputs of the wallet, which the wallet that holds the spend
     * key exported, and check which of the outputs they spend. The wallet that only reads cannot sign
     * them itself: without the import it cannot know its spent money, and its balance says that money
     * it spent is still there.
     *
     * @param keyImages are the key images to import
     * @param offset is the index of the first key image among the outputs of the wallet
     * @return the height of the wallet, and the amounts that the key images spent and left unspent
     * @throws MoneroError if the wallet is closed, the key images are not valid, or their signatures do
     * not pass the check of the wallet, which it makes itself over the one-time keys of the outputs
     */
    fun importKeyImages(keyImages: List<MoneroKeyImage>, offset: Long): MoneroKeyImageImportResult

    /**
     * Freeze an output, which the wallet does not spend while it stays frozen. The setting survives the syncs of the
     * wallet.
     *
     * @param keyImage is the key image of the output to freeze
     * @throws MoneroError if the wallet is closed, or it does not have the output of the key image
     */
    fun freezeOutput(keyImage: String)

    /**
     * Thaw a frozen output, which the wallet spends again.
     *
     * @param keyImage is the key image of the output to thaw
     * @throws MoneroError if the wallet is closed, or it does not have the output of the key image
     */
    fun thawOutput(keyImage: String)

    /**
     * Get whether an output is frozen.
     *
     * @param keyImage is the key image of the output
     * @return true if the output of the key image is frozen
     * @throws MoneroError if the wallet is closed, or it does not have the output of the key image
     */
    fun isOutputFrozen(keyImage: String): Boolean

    /**
     * Scan the transactions of their hashes. A light wallet server does not carry the transactions of the chain: the
     * call syncs the wallet when the list is empty, and refuses a list that names transactions.
     *
     * @param txHashes are the hashes of the transactions to scan, which must be empty
     * @throws MoneroError if the wallet is closed, or the list names a transaction
     */
    fun scanTxs(txHashes: List<String>)

    // ------------------------------- LISTENERS ----------------------------------

    /**
     * Register a listener, which is notified of the sync of the wallet, of its new blocks, of the changes of its balances and of the
     * outputs that it receives and spends, one notification after the other and in order. They are notified on a thread of the listener,
     * which does not hold the other calls of the wallet, so a notification can call the wallet. A notification that does not return
     * holds the next ones, and the close of the wallet. A listener that throws is skipped for that notification. A listener that is
     * registered already stays as it is.
     *
     * @param listener is the listener to register
     * @throws MoneroError if the wallet is closed
     */
    fun addListener(listener: MoneroWalletListener)

    /**
     * Unregister a listener.
     *
     * @param listener is a listener that was registered with the wallet
     * @throws MoneroError if the wallet is closed, or the listener is not registered
     */
    fun removeListener(listener: MoneroWalletListener)

    /**
     * Get the listeners that are registered with the wallet, in the order that they were added.
     *
     * @return the listeners
     * @throws MoneroError if the wallet is closed
     */
    fun getListeners(): List<MoneroWalletListener>

    // ------------------------------- STATE ----------------------------------

    /**
     * Get the network of the wallet.
     *
     * @return the network type
     * @throws MoneroError if the wallet is closed
     */
    fun getNetworkType(): MoneroNetworkType

    /**
     * Check if the wallet is view-only, which means it has no private spend key.
     *
     * @return true if the wallet is view-only, false otherwise
     * @throws MoneroError if the wallet is closed
     */
    fun isViewOnly(): Boolean

    /**
     * Check if the wallet is closed.
     *
     * @return true if the wallet is closed, false otherwise
     */
    fun isClosed(): Boolean

    fun close(save: Boolean)

    companion object {

        // the length of a transaction hash that an error of a relay names
        private const val HASH_LENGTH = 64

        /**
         * The language that a wallet writes its seed in when none is given.
         */
        const val DEFAULT_LANGUAGE = "English"

        /**
         * Create a light wallet, which registers the address with the server. A config with a seed restores the
         * wallet from the seed, a config with its keys restores it from them, and a config with neither creates a
         * wallet with a new random seed. A wallet that the server has is not created again.
         *
         * @param config is the configuration of the wallet, which needs its network type and the keys or the seed to
         * restore, and can give the restore height and name the language of the seed
         * @param connection is the connection to the light wallet server
         * @return the new wallet
         * @throws MoneroError if the configuration is invalid, or the server already has the wallet
         */
        fun createWallet(config: MoneroWalletConfig, connection: MoneroRpcConnection): MoneroWalletLight {
            requireNetworkType(config)
            return wallet(config, connection) { lib, json, conn, out ->
                lib.monero_wallet_light_create(json, conn, out)
            }
        }

        /**
         * Open a light wallet from its light wallet server, which the server has to have: a config with a seed
         * restores the wallet from the seed, a config with its keys restores it from them, and a config with neither
         * fails. The wallet lives in memory, so supply the restore height of its first scan, which no file keeps.
         *
         * @param config is the configuration of the wallet, which needs its network type and the keys or the seed to
         * restore
         * @param connection is the connection to the light wallet server
         * @return the opened wallet
         * @throws MoneroError if the configuration is invalid, or the server does not have the wallet
         */
        fun openWallet(config: MoneroWalletConfig, connection: MoneroRpcConnection): MoneroWalletLight {
            requireNetworkType(config)
            return wallet(config, connection) { lib, json, conn, out -> lib.monero_wallet_light_open(json, conn, out) }
        }

        /**
         * Check if a light wallet server has a wallet. The config needs a seed, or the primary address and the
         * private view key, and a seed is read as the address and the view key that it gives. A wallet that the
         * server does not have is not an error.
         *
         * @param config is the configuration of the wallet to look for
         * @param connection is the connection to the light wallet server
         * @return true if the server has the wallet, false if it does not have it or it does not answer,
         * which the c abi of monero-c documents
         * @throws MoneroError if the configuration is invalid
         */
        fun walletExists(config: MoneroWalletConfig, connection: MoneroRpcConnection): Boolean {
            requireNetworkType(config)
            val lib = MoneroNative.lib
            val conn = PointerByReference()
            MoneroNative.ok(lib.monero_rpc_connection_create(MoneroJson.serialize(connection), conn))
            try {
                val exists = ByteByReference()
                MoneroNative.ok(lib.monero_wallet_light_wallet_exists(MoneroJson.serialize(config), conn.value, exists))
                return exists.value.toInt() != 0
            } finally {
                lib.monero_rpc_connection_free(conn.value)
            }
        }

        /**
         * Read the transactions that a relay of a light wallet already sent, from the error it threw when a later one
         * failed. A relay, a transfer and a sweep throw an error that names the transactions that reached the server
         * before the failure, which no list the call returns names: the transactions are on the network and the wallet
         * tracks them, and the caller that rebuilds learns from this what it must not send again. The hashes are read
         * from the text of the error, so an error that says that transactions were already relayed and whose hashes
         * cannot be read from it is refused, since a caller that reads no hash would send again what the server took.
         *
         * @param error is the error that a call of [MoneroWalletLight.relayTx], [MoneroWalletLight.submitTxs],
         * [MoneroWalletLight.createTxs] or a sweep of a light wallet threw
         * @return the hashes of the transactions that the server took, which is empty when the error names none
         * @throws MoneroError if the error says that transactions were already relayed, and their hashes cannot be
         * read from its text
         */
        fun relayedHashes(error: MoneroError): List<String> {
            val message = error.message ?: return emptyList()
            val segment = message.substringAfter("already relayed: ", "").substringBefore("; ")
            val hashes = segment.split(", ").filter { hash ->
                hash.length == HASH_LENGTH && hash.all { it in '0'..'9' || it in 'a'..'f' }
            }
            if (hashes.isEmpty() && message.contains("already relayed")) {
                throw MoneroError(
                    "The error says that transactions were already relayed, and their hashes cannot be read " +
                        "from it: $message"
                )
            }
            return hashes
        }

        private fun requireNetworkType(config: MoneroWalletConfig) {
            if (config.networkType == null) throw MoneroError("Must provide wallet network type")

            // the c reads the height as an unsigned number, which a negative one is not
            if ((config.restoreHeight ?: 0) < 0) throw MoneroError("Wallet restore height cannot be negative: ${config.restoreHeight}")
        }

        // the connection handle is only read by the call, which the C ABI documents, so it is freed right after it
        private fun wallet(
            config: MoneroWalletConfig,
            connection: MoneroRpcConnection,
            call: (MoneroC, String, Pointer, PointerByReference) -> Int
        ): MoneroWalletLight {
            val lib = MoneroNative.lib
            val json = MoneroJson.serialize(config)
            val conn = PointerByReference()
            MoneroNative.ok(lib.monero_rpc_connection_create(MoneroJson.serialize(connection), conn))
            val out = PointerByReference()
            try {
                MoneroNative.ok(call(lib, json, conn.value, out))
            } finally {
                lib.monero_rpc_connection_free(conn.value)
            }
            return MoneroWalletLightDefault.of(out.value)
        }
    }
}
