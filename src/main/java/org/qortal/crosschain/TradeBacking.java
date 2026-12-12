package org.qortal.crosschain;

import java.util.Arrays;
import org.qortal.asset.Asset;
import org.qortal.block.BlockChain;
import org.qortal.data.at.ATData;
import org.qortal.data.crosschain.CrossChainTradeData;
import org.qortal.data.crosschain.TradeBotData;
import org.qortal.repository.DataException;
import org.qortal.repository.Repository;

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
				&& buyer.getTradeNativeAddress().equals(trade.qortalPartnerAddress);
	}
}
