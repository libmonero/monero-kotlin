# Known issues

What the light wallet does that a caller should know about before it surprises them. Each is a behavior of a dependency or a decision that the tests pin, not a bug that waits for a fix.

## A light wallet server can stall the scan of a quiet chain

monero-lws wakes its scanner with a zmq publish when the chain moves. A quiet chain can lose the wake, which a scan that waits for the next block waits out: the scan of a wallet that has nothing new can take minutes, and ends with the blocks that the chain made meanwhile. The waits of the tests bound themselves by the height of the daemon's chain and not by what the server answers for the account, so a stalled scan reads as a slow one and not as a wrong answer.

## A light wallet server answers a sentinel for an account that never scanned

monero-lws seeds an account from the last checkpoint that its database carries, and answers the height of that checkpoint as the start, the scan and the chain of an account that never scanned. A caller that reads the answer of a fresh account sees the checkpoint where it expects the chain. The waits of the tests tell the three apart by bounding the scan strictly below the chain of the daemon, which a sentinel never is.

## The sign of an unsigned set checks the set only when the caller hands it over

Signing an unsigned set takes the commitment that describing the set answered, and refuses a set that does not match it, so the set that signs is the set that was described. The refusal is the path of [MoneroWalletLight.describeUnsignedTxSet](../src/main/kotlin/monero/wallet/MoneroWalletLight.kt), which answers the set with its commitment, and of the sign that takes that set. The [sign that takes the raw hex](../src/main/kotlin/monero/wallet/MoneroWalletLight.kt) of the set skips the check — a hex that was swapped or rewritten after its describe is signed unseen — which its KDoc names. A caller that wants the check takes the described set, which cannot be made without one.

## The light wallet has no listeners

The wallet of a light server reports nothing to a listener: the class has no way to add one, and no event of a block, a transfer or a sync reaches the caller until the caller asks for it. The C ABI of monero-c serves the listeners of a light handle, so this is a gap of the surface of this library and not of the server: a caller that needs the events of a light wallet polls.

