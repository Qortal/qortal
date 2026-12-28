package org.qortal.crosschain;

import java.util.Arrays;
import java.util.concurrent.locks.ReentrantLock;
import org.qortal.asset.Asset;
import org.qortal.block.BlockChain;
import org.qortal.controller.Controller;
import org.qortal.crypto.Crypto;
import org.qortal.data.at.ATData;
import org.qortal.data.crosschain.CrossChainTradeData;
import org.qortal.data.crosschain.TradeBotData;
import org.qortal.repository.DataException;
import org.qortal.repository.Repository;
import org.qortal.transaction.MessageTransaction;
import org.qortal.transaction.Transaction.ValidationResult;

/** Local buyer safety policy. Never changes AT execution or the stored mode. */
public final class TradeBacking {
	private TradeBacking() {}

	// Allow a full execution round for locking and another for redemption.
	// Recheck at redemption because intervening execution can consume more fees.
	public static boolean covers(long balance, long payment, int rounds) {
		BlockChain.CiyamAtSettings fees = BlockChain.getInstance().getCiyamAtSettings();
		return payment > 0 && balance >= payment && rounds > 0 && fees.maxStepsPerRound > 0
				&& fees.feePerStep >= 0 && (balance - payment) / rounds / fees.maxStepsPerRound >= fees.feePerStep;
	}

	public static boolean usable(ATData at, CrossChainTradeData trade, AcctMode required) {
		return at != null && at.getAssetId() == Asset.QORT && !at.getIsFinished() && !at.getHadFatalError() && !at.getIsFrozen()
				&& trade != null && trade.mode == required && trade.expectedForeignAmount > 0
				&& at.getATAddress().equals(trade.qortalAtAddress)
				&& (required == AcctMode.OFFERING || required == AcctMode.TRADING)
				&& covers(trade.qortBalance, trade.qortAmount, required == AcctMode.OFFERING ? 2 : 1);
	}

	/** Re-read the AT and confirmed balance rather than trusting the listing snapshot. */
	public static boolean currentOffer(Repository repository, ACCT acct, CrossChainTradeData offer) throws DataException {
		if (offer == null || offer.mode != AcctMode.OFFERING || offer.qortalAtAddress == null)
			return false;
		ATData at = repository.getATRepository().fromATAddress(offer.qortalAtAddress);
		if (at == null || !Arrays.equals(at.getCodeHash(), acct.getCodeBytesHash()))
			return false;
		CrossChainTradeData current = acct.populateTradeData(repository, at);
		return usable(at, current, AcctMode.OFFERING) && current.qortAmount == offer.qortAmount
				&& current.expectedForeignAmount == offer.expectedForeignAmount
				&& current.tradeTimeout == offer.tradeTimeout
				&& Arrays.equals(current.creatorForeignPKH, offer.creatorForeignPKH);
	}

	// At tip H, allow H+1 for inclusion, H+2 for execution and H+3 for one
	// delayed block. Refund takes precedence at equality, so require H+4.
	public static boolean hasRedemptionWindow(Repository repository, CrossChainTradeData trade) throws DataException {
		if (trade == null || trade.tradeRefundHeight == null)
			return false;
		int tip = repository.getBlockRepository().getBlockchainHeight();
		return tip > 0 && (long) trade.tradeRefundHeight - tip >= 4;
	}

	/** Called after discarding repository changes. Keep the final check and import on the same tip. */
	public static ValidationResult submitRedemption(Repository repository, TradeBotData buyer,
			MessageTransaction message) throws DataException {
		return submitChecked(message, () -> canRedeem(repository, buyer));
	}

	/** Legacy manual endpoints have a signed request instead of a saved buyer record. */
	public static ValidationResult submitManualRedemption(Repository repository, ACCT acct,
			CrossChainTradeData expected, String partner, byte[] secret, MessageTransaction message) throws DataException {
		return submitChecked(message, () -> {
			ATData at = repository.getATRepository().fromATAddress(expected.qortalAtAddress);
			if (at == null || !Arrays.equals(at.getCodeHash(), acct.getCodeBytesHash()))
				return false;
			CrossChainTradeData trade = acct.populateTradeData(repository, at);
			return usable(at, trade, AcctMode.TRADING) && partner.equals(trade.qortalPartnerAddress)
					&& trade.qortAmount == expected.qortAmount && trade.expectedForeignAmount == expected.expectedForeignAmount
					&& Arrays.equals(Crypto.hash160(secret), trade.hashOfSecretA)
					&& hasRedemptionWindow(repository, trade);
		});
	}

	@FunctionalInterface
	private interface RedemptionCheck {
		boolean valid() throws DataException;
	}

	private static ValidationResult submitChecked(MessageTransaction message, RedemptionCheck check) throws DataException {
		ReentrantLock lock = Controller.getInstance().getBlockchainLock();
		lock.lock();
		try {
			if (!check.valid())
				return ValidationResult.INVALID_AT_TRANSACTION;
			return message.importAsUnconfirmed();
		} finally {
			lock.unlock();
		}
	}

	public static boolean canRedeem(Repository repository, TradeBotData buyer) throws DataException {
		ATData at = repository.getATRepository().fromATAddress(buyer.getAtAddress());
		if (at == null)
			return false;
		ACCT acct = SupportedBlockchain.getAcctByCodeHash(at.getCodeHash());
		if (acct == null)
			return false;
		CrossChainTradeData trade = acct.populateTradeData(repository, at);
		return usable(at, trade, AcctMode.TRADING) && trade.qortAmount == buyer.getQortAmount()
				&& trade.expectedForeignAmount == buyer.getForeignAmount()
				&& trade.hashOfSecretA != null && Arrays.equals(trade.hashOfSecretA, buyer.getHashOfSecret())
				&& trade.lockTimeA != null && trade.lockTimeA.equals(buyer.getLockTimeA())
				&& buyer.getTradeNativeAddress().equals(trade.qortalPartnerAddress)
				&& hasRedemptionWindow(repository, trade);
	}
}
