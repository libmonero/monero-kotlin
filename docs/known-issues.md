# Known issues

What the light wallet does that a caller should know about before it surprises them. Each is a behavior of a dependency that the tests pin, not a bug that waits for a fix.

## A light wallet server can stall the scan of a quiet chain

monero-lws wakes its scanner with a zmq publish when the chain moves. A quiet chain can lose the wake, which a scan that waits for the next block waits out: the scan of a wallet that has nothing new can take minutes, and ends with the blocks that the chain made meanwhile. The waits of the tests bound themselves by the height of the daemon's chain and not by what the server answers for the account, so a stalled scan reads as a slow one and not as a wrong answer.

## A light wallet server answers a sentinel for an account that never scanned

monero-lws seeds an account from the last checkpoint that its database carries, and answers the height of that checkpoint as the start, the scan and the chain of an account that never scanned. A caller that reads the answer of a fresh account sees the checkpoint where it expects the chain. The waits of the tests tell the three apart by bounding the scan strictly below the chain of the daemon, which a sentinel never is.

