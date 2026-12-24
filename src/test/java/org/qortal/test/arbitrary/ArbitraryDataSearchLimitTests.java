package org.qortal.test.arbitrary;

import org.apache.commons.lang3.reflect.FieldUtils;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.qortal.account.PrivateKeyAccount;
import org.qortal.arbitrary.ArbitraryDataFile;
import org.qortal.arbitrary.ArbitraryDataFile.ResourceIdType;
import org.qortal.arbitrary.ArbitraryDataReader;
import org.qortal.arbitrary.misc.Service;
import org.qortal.controller.arbitrary.ArbitraryDataFileListManager;
import org.qortal.controller.arbitrary.ArbitraryDataFileManager;
import org.qortal.controller.arbitrary.ArbitraryDataManager;
import org.qortal.data.network.PeerData;
import org.qortal.data.transaction.ArbitraryTransactionData.Method;
import org.qortal.data.transaction.RegisterNameTransactionData;
import org.qortal.network.Peer;
import org.qortal.network.PeerAddress;
import org.qortal.repository.DataException;
import org.qortal.repository.Repository;
import org.qortal.repository.RepositoryManager;
import org.qortal.test.common.ArbitraryUtils;
import org.qortal.test.common.Common;
import org.qortal.test.common.TransactionUtils;
import org.qortal.test.common.transaction.TestTransaction;
import org.qortal.transaction.RegisterNameTransaction;
import org.qortal.utils.Base58;
import org.qortal.utils.NTP;

import java.nio.file.Files;
import java.util.Random;

import static org.junit.Assert.*;

public class ArbitraryDataSearchLimitTests extends Common {

    private static final long MINUTE = 60 * 1000L;

    private final ArbitraryDataFileListManager fileListManager = ArbitraryDataFileListManager.getInstance();

    private byte[] signature;
    private String signature58;

    @Before
    public void beforeTest() throws DataException {
        Common.useDefaultSettings();
        NTP.setFixedOffset(0L);

        this.signature = new byte[64];
        new Random().nextBytes(this.signature);
        this.signature58 = Base58.encode(this.signature);

        this.useAllSearches();
    }

    /** Does as many searches as are allowed before they are 6 hours apart, and enough direct requests for those to be 1 hour apart. */
    private void useAllSearches() {
        for (int i = 0; i < 40; i++) {
            this.fileListManager.addToSignatureRequests(this.signature58, true, false);
        }
        for (int i = 0; i < 10; i++) {
            this.fileListManager.addToSignatureRequests(this.signature58, false, true);
        }
    }

    @After
    public void afterTest() {
        this.fileListManager.removeFromSignatureRequests(this.signature58);
        NTP.setFixedOffset(0L);
    }

    @Test
    public void testSearchesBackOffWithoutProgress() {
        NTP.setFixedOffset(30 * MINUTE);
        assertTrue(this.fileListManager.isSignatureRateLimited(this.signature));

        NTP.setFixedOffset(6 * 60 * MINUTE + 1000L);
        assertFalse(this.fileListManager.isSignatureRateLimited(this.signature));
    }

    @Test
    public void testReceivedChunkAllowsSearchEachMinute() throws DataException {
        this.receiveChunk();

        NTP.setFixedOffset(30 * 1000L);
        assertTrue(this.fileListManager.isSignatureRateLimited(this.signature));

        NTP.setFixedOffset(MINUTE + 1000L);
        assertFalse(this.fileListManager.isSignatureRateLimited(this.signature));
    }

    @Test
    public void testSearchesBackOffAgainOnceChunksStop() throws DataException {
        this.receiveChunk();

        for (int i = 0; i < 28; i++) {
            this.fileListManager.addToSignatureRequests(this.signature58, true, false);
        }

        NTP.setFixedOffset(30 * MINUTE);
        assertTrue(this.fileListManager.isSignatureRateLimited(this.signature));
    }

    @Test
    public void testChunksOfInvalidDataDontAllowMoreSearches() throws Exception {
        String name = "TEST";
        String identifier = "test_identifier";
        Service service = Service.ARBITRARY_DATA;
        FieldUtils.writeField(ArbitraryDataManager.getInstance(), "powDifficulty", 1, true);

        try (final Repository repository = RepositoryManager.getRepository()) {
            PrivateKeyAccount alice = Common.getTestAccount(repository, "alice");
            RegisterNameTransactionData transactionData = new RegisterNameTransactionData(TestTransaction.generateBase(alice), name, "");
            transactionData.setFee(new RegisterNameTransaction(null, null).getUnitFee(transactionData.getTimestamp()));
            TransactionUtils.signAndMint(repository, transactionData, alice);

            ArbitraryDataFile arbitraryDataFile = ArbitraryUtils.createAndMintTxn(repository, Base58.encode(alice.getPublicKey()),
                    ArbitraryUtils.generateRandomDataPath(1000), name, identifier, Method.PUT, service, alice, 100);

            // Data that doesn't match the hash in the transaction
            Files.write(arbitraryDataFile.getFilePath(), new byte[1000]);
            this.signature = arbitraryDataFile.getSignature();
        }
        this.fileListManager.removeFromSignatureRequests(this.signature58);
        this.signature58 = Base58.encode(this.signature);
        this.useAllSearches();

        try {
            new ArbitraryDataReader(name, ResourceIdType.NAME, service, identifier).loadSynchronously(true);
            fail("Loading should fail because the data doesn't match its hash");
        } catch (DataException e) {
            // Expected
        }

        // The chunks were deleted, so they could be requested once more
        this.receiveChunk();

        NTP.setFixedOffset(30 * MINUTE);
        assertTrue(this.fileListManager.isSignatureRateLimited(this.signature));
    }

    /** Receives a chunk that we asked for, from a peer. */
    private void receiveChunk() throws DataException {
        byte[] content = new byte[100];
        new Random().nextBytes(content);
        ArbitraryDataFile chunk = new ArbitraryDataFile(content, this.signature, false);

        Peer peer = new Peer(new PeerData(PeerAddress.fromString("192.0.2.1:12394")), Peer.NETWORKDATA);
        ArbitraryDataFileManager.getInstance().addGuardTracking(chunk.getHash58());
        ArbitraryDataFileManager.getInstance().receivedArbitraryDataFile(peer, chunk);

        assertTrue(ArbitraryDataFile.fromHash58(chunk.getHash58(), this.signature).exists());
    }

}
