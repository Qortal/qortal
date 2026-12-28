package org.qortal.test.crosschain;

import org.qortal.asset.Asset;
import org.qortal.crosschain.ACCT;
import org.qortal.crosschain.AcctMode;
import org.qortal.data.at.ATData;
import org.qortal.data.crosschain.CrossChainTradeData;
import org.qortal.repository.ATRepository;
import org.qortal.repository.DataException;
import org.qortal.repository.Repository;

import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.*;

/** Supply the live AT lookup for wallet tests while retaining real recovery persistence. */
public class FundedOfferFixture {
	public final Repository repository;
	public final ACCT acct;

	public FundedOfferFixture(Repository real, ACCT implementation, CrossChainTradeData offer) throws DataException {
		offer.mode = AcctMode.OFFERING;
		offer.qortBalance = offer.qortAmount + 100_000_000L;
		repository = mock(Repository.class, delegatesTo(real));
		ATRepository ats = mock(ATRepository.class, delegatesTo(real.getATRepository()));
		doReturn(ats).when(repository).getATRepository();
		ATData at = mock(ATData.class);
		when(at.getAssetId()).thenReturn(Asset.QORT);
		when(at.getATAddress()).thenReturn(offer.qortalAtAddress);
		when(at.getCodeHash()).thenReturn(implementation.getCodeBytesHash());
		doReturn(at).when(ats).fromATAddress(offer.qortalAtAddress);
		acct = spy(implementation);
		doReturn(offer).when(acct).populateTradeData(repository, at);
	}
}
