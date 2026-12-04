package monero.wallet

import org.junit.jupiter.api.Tag

/**
 * The notifications of a wallet of a monero-wallet-rpc server, which [BaseMoneroWalletListenersTest] tests.
 */
@Tag("integration")
class MoneroWalletRpcListenersIntegrationTest : BaseMoneroWalletListenersTest() {

    override val wallets: TestWallets = RpcTestWallets

    // The wallet of a server is polled, and tells the output in every state that the full wallet does: in the pool, in a block, and
    // unlocked, which the states of the base test name
}
