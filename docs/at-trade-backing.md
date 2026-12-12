# ACCT trade backing checks

These changes apply to local trading policy. They do not alter AT bytecode,
block validation, historical records or existing contracts. A contract's mode
alone cannot establish payment. Check confirmed outgoing QORT transactions
to the intended receiver against the advertised amount. A submitted message,
a finished AT or a bot completion state by itself does not prove settlement.

## Node checks

* List offers with `GET /crosschain/tradeoffers`. Only active, unfrozen QORT
  contracts with a positive payment and foreign amount qualify. The reserve
  covers two maximum execution rounds for an offer and one for a locked trade,
  using the node's configured step cap and fee. This is a margin, not a
  guarantee of future execution costs.
* Use authenticated `GET /crosschain/tradeoffers/unsafe` on a synced node
  to audit unfinished ACCTs across supported chains. Protect the API key in
  the request header. This scan reads all active ACCTs. Run on demand.
* Inspect `GET /crosschain/trade/{ataddress}` for a specific contract, including
  finished contracts. It preserves the reported mode and returns `atFinished`.
  For OFFERING and TRADING, `backingValid` describes current eligibility.
  A finished contract still reporting TRADING is ineligible. Examine the
  payment records separately before drawing conclusions about either asset.
* WebSocket consumers should remove an UNAVAILABLE entry from the active
  order book. This notification is not a settlement event.

## Release checks

Build Core with `mvn package` and test on an isolated, synced node first.
Install the matching Hub build after Core. Earlier nodes omit the backing
fields and the updated Hub will decline purchases. Check local API key
discovery and validation before enabling trading. Check an eligible offer
and an ineligible fixture through REST, WebSocket and the Hub approval flow.
Use the test chain for settlement and refund tests. Never use live funds
for these checks.

If validation fails, suspend new purchases. Retain wallet keys, pending
transaction journals and trade bot recovery state. Restore the previous
binaries through the normal release process if required, keeping purchases
disabled until the protections are available. Continue monitoring existing
trades and refund deadlines. Do not blindly resend an unconfirmed payment.
