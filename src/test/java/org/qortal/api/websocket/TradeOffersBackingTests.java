package org.qortal.api.websocket;

import org.junit.Test;
import org.qortal.asset.Asset;
import org.qortal.crosschain.ACCT;
import org.qortal.crosschain.AcctMode;
import org.qortal.data.at.ATData;
import org.qortal.data.at.ATStateData;
import org.qortal.data.crosschain.CrossChainTradeData;
import org.qortal.repository.ATRepository;
import org.qortal.repository.DataException;
import org.qortal.repository.Repository;
import org.qortal.test.common.Common;

import static org.junit.Assert.assertEquals;
import static org.mockito.Mockito.*;

public class TradeOffersBackingTests extends Common {
	@Test
	public void withdrawUnsafeListingsButPreserveHistory() throws DataException {
		Common.useDefaultSettings();
		Repository repo = mock(Repository.class);
		ATRepository ats = mock(ATRepository.class);
		ATStateData state = mock(ATStateData.class);
		ACCT acct = mock(ACCT.class);
		ATData at = new ATData("test", new byte[32], 0, Asset.QORT);
		CrossChainTradeData trade = new CrossChainTradeData();
		trade.mode = AcctMode.OFFERING;
		trade.qortalAtAddress = "test";
		trade.qortAmount = 111_00000000L;
		trade.expectedForeignAmount = 4440000;
		trade.qortBalance = 112_00000000L;
		when(repo.getATRepository()).thenReturn(ats);
		when(state.getATAddress()).thenReturn("test");
		when(ats.fromATAddress("test")).thenReturn(at);
		when(acct.populateTradeData(repo, state)).thenReturn(trade);

		assertEquals(AcctMode.OFFERING, TradeOffersWebSocket.readForListing(repo, acct, state).mode);
		trade.qortBalance = 1_000_000;
		assertEquals(AcctMode.UNAVAILABLE, TradeOffersWebSocket.readForListing(repo, acct, state).mode);
		at.setIsFinished(true);
		trade.mode = AcctMode.TRADING;
		assertEquals(AcctMode.UNAVAILABLE, TradeOffersWebSocket.readForListing(repo, acct, state).mode);
		trade.mode = AcctMode.REDEEMED;
		assertEquals(AcctMode.REDEEMED, TradeOffersWebSocket.readForListing(repo, acct, state).mode);
	}
}
