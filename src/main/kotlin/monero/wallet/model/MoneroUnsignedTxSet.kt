package monero.wallet.model

/**
 * An unsigned set of transactions that carries the commitment which binds it, so a signer that takes
 * the set cannot skip the check of the set that the commitment names.
 * [monero.wallet.MoneroWalletLight.describeUnsignedTxSet] answers it.
 */
class MoneroUnsignedTxSet internal constructor(val unsignedTxHex: String, val unsignedCommitment: String)
